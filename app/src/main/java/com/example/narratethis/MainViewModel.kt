package com.example.narratethis

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.util.Date

enum class Screen { Docs, Player }

data class LastDoc(val id: String, val title: String, val mimeType: String, val progress: Float)

data class UiState(
    val screen: Screen = Screen.Docs,
    val authorized: Boolean = false,
    val search: String = "",
    val docs: List<DriveDoc> = emptyList(),
    val loading: Boolean = false,
    /** What a long-running load is doing, e.g. "Reading page 3 of 40…". */
    val status: String? = null,
    val error: String? = null,
    /** A short confirmation to show once, e.g. after reloading a document. */
    val notice: String? = null,
    /** Set when Google needs the user to approve Drive access; the UI launches it. */
    val consent: PendingIntent? = null,
    val lastDoc: LastDoc? = null,
    val account: String? = null,
    /** Why the document list couldn't be loaded, shown in place of the list. */
    val listError: String? = null,
    /** Pages photographed with the camera so far, waiting to be read. */
    val capturedPages: Int = 0,
)

class MainViewModel(private val app: Application) : AndroidViewModel(app) {
    val narrator = Narrator.get(app)
    private val drive = GoogleDrive(app)

    /** Photos of pages taken so far, and the file the camera app is currently saving into. */
    private val photos = mutableListOf<File>()
    private var pendingPhoto: File? = null

    private val _ui = MutableStateFlow(
        UiState(screen = if (narrator.state.value.doc != null) Screen.Player else Screen.Docs)
    )
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    init {
        refreshLastDoc()
        // Connect silently if the user already granted access before.
        viewModelScope.launch {
            try {
                drive.authorize()
                _ui.update { it.copy(authorized = true) }
                refresh()
            } catch (_: Exception) {
                // Not connected yet; the user can tap "Connect Google Drive".
            }
        }
    }

    fun connect() = launchWithErrors {
        drive.authorize()
        _ui.update { it.copy(authorized = true) }
        loadDocs()
    }

    fun consentLaunched() = _ui.update { it.copy(consent = null) }

    fun onConsentResult(data: Intent?) = launchWithErrors {
        drive.completeAuthorization(data)
        _ui.update { it.copy(authorized = true) }
        loadDocs()
    }

    fun setSearch(text: String) = _ui.update { it.copy(search = text) }

    fun refresh() = launchWithErrors { loadDocs() }

    /** Downloads the latest version of a document from Drive and opens it. */
    fun openDoc(doc: DriveDoc) = launchWithErrors { fetchAndLoad(doc) }

    /** Re-downloads the open document from Drive, keeping the place (and playing if it was). */
    fun reloadCurrent() {
        val s = narrator.state.value
        val id = s.docId ?: return
        if (s.mimeType == PHONE_SCAN) return // only exists on the phone
        launchWithErrors {
            if (fetchAndLoad(DriveDoc(id, s.title, "", s.mimeType), force = true)) {
                _ui.update { it.copy(notice = "Reloaded the latest version from Google Drive") }
            }
            if (s.isPlaying) narrator.play()
        }
    }

    /** Re-opens the last document, refreshing it from Drive when possible. */
    fun continueLast() {
        val last = _ui.value.lastDoc ?: return
        if (last.mimeType == PHONE_SCAN) {
            if (narrator.state.value.docId != last.id) {
                val text = narrator.cachedText(last.id) ?: return
                narrator.load(last.id, last.title, text, PHONE_SCAN)
            }
            _ui.update { it.copy(screen = Screen.Player) }
        } else if (_ui.value.authorized) {
            openDoc(DriveDoc(last.id, last.title, "", last.mimeType))
        } else if (narrator.state.value.docId == last.id || narrator.restoreLast()) {
            _ui.update { it.copy(screen = Screen.Player) }
        }
    }

    /**
     * Loads a document into the narrator from Drive or, if Drive can't be reached, from the
     * copy saved on the phone. Returns true if the latest version came from Drive.
     */
    private suspend fun fetchAndLoad(doc: DriveDoc, force: Boolean = false): Boolean {
        val fromDrive = try {
            if (needsOcr(doc.mimeType)) fetchWithOcr(doc, force)
            else drive.fetchText(doc)
        } catch (e: ConsentRequiredException) {
            throw e
        } catch (e: Exception) {
            if (narrator.cachedText(doc.id) == null) throw e
            _ui.update {
                it.copy(error = "Couldn't load the latest version (${describeError(e)}). " +
                    "Using the copy saved on your phone, which may be out of date.")
            }
            null
        }
        val text = fromDrive ?: narrator.cachedText(doc.id) ?: return false
        narrator.load(doc.id, doc.name, text, doc.mimeType)
        _ui.update { it.copy(screen = Screen.Player) }
        return fromDrive != null
    }

    /**
     * Reads a PDF or image with text recognition. That can take minutes for a long PDF, so
     * the text saved on the phone is reused while the file is unchanged in Drive, unless
     * [force] (the reload button) asks to read it again.
     */
    private suspend fun fetchWithOcr(doc: DriveDoc, force: Boolean): String {
        val version = doc.modifiedTime.ifEmpty { drive.modifiedTime(doc.id) }
        val saved = narrator.cachedText(doc.id)
        if (!force && saved != null && narrator.savedVersion(doc.id) == version) return saved
        val text = drive.fetchText(doc) { status -> _ui.update { it.copy(status = status) } }
        narrator.saveVersion(doc.id, version)
        return text
    }

    // ---- Photos of pages ----

    /** A new file for the camera app to save the next photo into. */
    fun newPhotoUri(): Uri {
        val dir = File(app.cacheDir, "photos").apply { mkdirs() }
        val file = File(dir, "page-${System.currentTimeMillis()}.jpg")
        pendingPhoto = file
        return FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
    }

    /** Called when the camera app closes; keeps the photo unless it was cancelled. */
    fun onPhotoTaken(success: Boolean) {
        val file = pendingPhoto ?: return
        pendingPhoto = null
        if (success && file.length() > 0) photos += file else file.delete()
        _ui.update { it.copy(capturedPages = photos.size) }
    }

    fun discardPhotos() {
        photos.forEach { it.delete() }
        photos.clear()
        _ui.update { it.copy(capturedPages = 0) }
    }

    /** Reads the photographed pages, in the order they were taken, as one document. */
    fun readPhotos() {
        val files = photos.toList()
        photos.clear()
        _ui.update { it.copy(capturedPages = 0) }
        readImages(files.map(Uri::fromFile)) { files.forEach(File::delete) }
    }

    /**
     * Reads the text in one or more images (e.g. picked from the gallery) and opens them as
     * one document, one image per page. Pages without any text are skipped.
     */
    fun readImages(uris: List<Uri>, onDone: () -> Unit = {}) = launchWithErrors {
        try {
            val pages = mutableListOf<String>()
            uris.forEachIndexed { i, uri ->
                _ui.update {
                    it.copy(status = if (uris.size == 1) "Reading text in the image…"
                    else "Reading page ${i + 1} of ${uris.size}…")
                }
                try {
                    val bytes = withContext(Dispatchers.IO) {
                        app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    } ?: throw IOException("Couldn't open the image")
                    pages += Ocr.imageToText(bytes)
                } catch (e: IOException) {
                    if (uris.size == 1) throw e
                }
            }
            if (pages.isEmpty()) throw IOException("No text was found in these images")
            val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date())
            val title = "Scan · $date" + if (pages.size > 1) " (${pages.size} pages)" else ""
            narrator.load("scan-${System.currentTimeMillis()}", title, pages.joinToString("\n"), PHONE_SCAN)
            refreshLastDoc()
            _ui.update { it.copy(screen = Screen.Player) }
        } finally {
            onDone()
        }
    }

    override fun onCleared() {
        photos.forEach { it.delete() }
    }

    fun showDocs() {
        refreshLastDoc()
        _ui.update { it.copy(screen = Screen.Docs) }
    }

    fun dismissError() = _ui.update { it.copy(error = null) }

    fun dismissNotice() = _ui.update { it.copy(notice = null) }

    fun savedProgress(docId: String): Float? = narrator.savedProgress(docId)

    private fun refreshLastDoc() {
        _ui.update { it.copy(lastDoc = narrator.lastDoc()) }
    }

    private suspend fun loadDocs() {
        val docs = try {
            drive.listDocs(_ui.value.search)
        } catch (e: Exception) {
            _ui.update { it.copy(docs = emptyList(), listError = describeError(e)) }
            throw e
        }
        _ui.update { it.copy(docs = docs, listError = null) }
        if (_ui.value.account == null) {
            val email = drive.accountEmail()
            _ui.update { it.copy(account = email) }
        }
    }

    private fun launchWithErrors(block: suspend () -> Unit) {
        viewModelScope.launch {
            _ui.update { it.copy(loading = true, error = null) }
            try {
                block()
            } catch (e: ConsentRequiredException) {
                _ui.update { it.copy(consent = e.pendingIntent) }
            } catch (e: Exception) {
                _ui.update { it.copy(error = describeError(e)) }
            } finally {
                _ui.update { it.copy(loading = false, status = null) }
            }
        }
    }
}
