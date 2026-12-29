import groovy.json.JsonOutput
import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap

/**
 * ------------------------------------------------------------------------------------------------------------------------------
 * ** Google Photos File Manager App **
 *
 * Slideshow of Google Photos for a Hubitat Dashboard, with the photos stored on the hub (File Manager).
 *
 *   1. PICK    - user selects photos with the Google Photos Picker REST API
 *   2. SAVE    - app downloads a resized copy of each one into File Manager
 *   3. ROTATE  - each album's child device steps through http://HUB_IP/local/<file>
 *
 * Google is only needed while picking: once saved, photos keep showing even if the authorization expires.
 * Local network only - Hubitat's cloud relay limits the size of a response.
 *
 * Files:
 *   File Manager has no folders, so names follow File Manager+: folder_<Album>_<date taken>-<photo>.jpg, plus an
 *   (almost) empty folder_<Album>_folder.marker. The date makes sorting by name the same as sorting by date. The files ARE the album - there's no separate photo list to get out of sync, so
 *   images added, moved or deleted with File Manager+ are picked up too.
 *
 *  Changes:
 *  1.0.0 - 12/29/26 - initial version
 * ------------------------------------------------------------------------------------------------------------------------------
 **/

definition(
    name: 'Google Photos File Manager',
    namespace: 'jpage4500',
    author: 'Joe Page',
    description: 'Google Photos slideshow for Hubitat dashboards, with the photos stored in File Manager',
    importUrl: 'https://raw.githubusercontent.com/jpage4500/hubitat-drivers/master/google-photos-filemanager/google-photos-filemanager-app.groovy',
    category: 'Utility',
    menu: "Integrations",
    oauth: true,
    // endpoints, imports and slideshow ticks all update state; run one at a time so none overwrites another's changes
    singleThreaded: true,
    iconUrl: '',
    iconX2Url: '',
    iconX3Url: ''
)

preferences {
    page(name: 'mainPage')
}

mappings {
    path("/handleAuth") {
        action: [ GET: "handleAuthRedirect" ]
    }
    path("/album") {
        action: [ GET: "albumPage" ]
    }
    path("/status") {
        action: [ GET: "albumStatus" ]
    }
    path("/pick") {
        action: [ POST: "pickPhotos" ]
    }
    path("/cancel") {
        action: [ POST: "cancelPick" ]
    }
    path("/delete") {
        action: [ POST: "deletePhotos" ]
    }
}

@Field static final String CHILD_DRIVER = 'Google Photos File Manager Device'
@Field static final String README_URL = 'https://github.com/jpage4500/hubitat-drivers/blob/master/google-photos-filemanager/README.md'
@Field static final String TOKEN_URL = 'https://www.googleapis.com/oauth2/v4/token'
@Field static final String REDIRECT_URL = 'https://cloud.hubitat.com/oauth/stateredirect'
@Field static final String PICKER_BASE = 'https://photospicker.googleapis.com/v1'
@Field static final String PICKER_SCOPE = 'https://www.googleapis.com/auth/photospicker.mediaitems.readonly'

// same naming as File Manager+
@Field static final String FOLDER_PREFIX = 'folder_'
@Field static final String MARKER_SUFFIX = '_folder.marker'
// link that looks like a button; !important because the hub's page has its own link color
@Field static final String BUTTON_STYLE = 'display:inline-block;margin-top:6px;padding:8px 16px;border-radius:6px;background:#244D76;color:#fff !important;text-decoration:none'
// the album name is part of every photo's file name, which can be about 100 characters without it
@Field static final int MAX_ALBUM_NAME = 50
@Field static final List IMAGE_TYPES = ['jpg', 'jpeg', 'png', 'gif', 'webp']

// Google's photo URLs stop working after 60 minutes
@Field static final long PHOTO_URL_MS = 50 * 60 * 1000L

// dni -> import in progress. Kept out of state: the queue is large and changes with every photo. If it's lost
// (reboot, code update) the import starts over from the picker session and skips the photos already saved.
@Field static final Map IMPORTS = new ConcurrentHashMap()
// free space as last reported by the hub: [bytes, at]
@Field static final Map FREE_SPACE = new ConcurrentHashMap()

private logDebug(msg) {
    if (settings?.debugOutput) {
        log.debug "$msg"
    }
}

// ----------------------------------------------------------------------------
// UI
// ----------------------------------------------------------------------------
def mainPage() {
    // The hub installs an app on the first Done. Until then its links (album page, Google login) don't work, so on the
    // first visit Create Album presses Done (see showInstallButton) and installed() creates the album.
    boolean installed = app.getInstallationState() == 'COMPLETE'
    dynamicPage(name: "mainPage", install: true, uninstall: true) {
        createEndpointToken()
        section {
            href name: "instructionsHref", url: README_URL, title: "Step-by-step instructions", style: "external"
            showNotice()
        }
        if (state.accessToken == null) {
            section {
                showMessage("OAuth is not enabled for this app. In Hubitat go to <b>Apps Code</b> &rarr; open " +
                    "<b>Google Photos File Manager</b> &rarr; click <b>OAuth</b> (top-right) &rarr; <b>Enable OAuth in App</b> " +
                    "&rarr; <b>Update</b>. Then reopen this app.", true)
            }
            return
        }
        def files = null
        try {
            files = listHubFiles()
        } catch (e) {
            log.error("mainPage: ${e}")
        }
        section(header("Albums")) {
            if (files == null) {
                showMessage("Could not read the hub's file list - check logs", true)
            } else if (installed) {
                showAlbums(files)
                input 'createAlbum', 'button', title: 'Create Album & Device', submitOnChange: true
            } else {
                showAlbumName()
                showInstallButton()
            }
        }
        if (files != null) {
            section(header("Storage")) {
                showStorage(files)
                input 'reserveMb', 'number', title: 'Stop adding photos when free space drops below (MB)', defaultValue: 100, range: '0..100000', submitOnChange: true
            }
        }
        section(header("Google Setup")) {
            paragraph "Only needed to add photos. Photos already on the hub keep showing without it."
            input 'clientId', 'text', title: 'Client ID', required: false, submitOnChange: true
            input 'clientSecret', 'password', title: 'Client Secret', required: false, submitOnChange: true
            if (installed) {
                showAuthorize()
            } else {
                paragraph "<small>You'll connect to Google after creating the album. This can also wait until later.</small>"
            }
        }
        section(header("Slideshow Settings")) {
            input 'maxSize', 'number', title: 'Max image size (px, longest edge)', description: 'Applies to photos added from now on', defaultValue: 1920, range: '200..8192', submitOnChange: true
            input 'refreshInterval', 'number', title: 'Refresh interval', defaultValue: 60, range: '5..3600', required: true, submitOnChange: true
            input 'refreshUnits', 'enum', title: 'Refresh interval -- units', defaultValue: 'seconds', options: ['seconds', 'minutes'], required: true, submitOnChange: true
            input 'shuffle', 'bool', title: 'Shuffle photo order?', defaultValue: false, submitOnChange: true
        }
        section(header("Other")) {
            input name: "debugOutput", type: "bool", title: "Enable Debug Logging?", defaultValue: false, submitOnChange: true
        }
    }
}

// createAccessToken() throws if OAuth isn't enabled in Apps Code; an app can't enable it for itself
private void createEndpointToken() {
    if (state.accessToken != null) return
    try {
        createAccessToken()
    } catch (e) {
        log.error("createEndpointToken: OAuth likely not enabled: ${e}")
    }
}

def showAlbums(List files) {
    Map albums = state.albums ?: [:]
    List folderNames = folderNamesIn(files)
    albums.each { dni, info ->
        def child = getChildDevice(dni)
        if (child == null) return
        List photos = photosIn(info.folder, files, folderNames)
        String name = escapeHtml(child.label)
        String url = "${getFullLocalApiServerUrl()}/album?album=${dni}&access_token=${state.accessToken}"
        String progress = state.sessions?.get(dni)?.status == 'importing' ? " &mdash; adding photos&hellip;" : ""
        paragraph "<b>${name}</b> &mdash; ${countOf(photos.size(), 'photo')}, ${formatBytes(totalSize(photos))}${progress}<br>" +
            "<small>stored as <code>${FOLDER_PREFIX}${info.folder}_*</code></small><br>" +
            "<a href='${url}' target='_blank' style='${BUTTON_STYLE}'>View / add / remove photos</a>"
        if (state.confirmDelete == dni) {
            paragraph "<b>Delete '${name}'?</b> Its device is removed either way."
            input "delKeep_${dni}", 'button', title: "Keep the photos", width: 4, submitOnChange: true
            input "delAll_${dni}", 'button', title: "Delete ${countOf(photos.size(), 'photo')} too", width: 4, submitOnChange: true
            input "delCancel", 'button', title: "Cancel", width: 4, submitOnChange: true
        } else {
            input "del_${dni}", 'button', title: "Delete '${name}'", submitOnChange: true
        }
    }
    if (!albums) paragraph "No albums yet. Create one below."
    showAlbumName()
}

def showAlbumName() {
    // not submitted on change before the app is installed: that would redraw the page while Create Album is being clicked
    input 'newAlbumName', 'text', title: 'New album name (e.g. "Kids")', required: false, submitOnChange: app.getInstallationState() == 'COMPLETE'
}

// Create Album for the first visit: presses the page's own Done button, but returns to this page instead of the app list.
// If a hub update changes how that works, it does what Done does.
def showInstallButton() {
    String page = "/installedapp/configure/${app.id}/mainPage"
    paragraph """<a href='#' role='button' onclick='gpfmInstall();return false;' style='${BUTTON_STYLE}'>Create Album &amp; Device</a>
<script>
window.gpfmInstall = function() {
    var name = document.querySelector('[name="settings[newAlbumName]"]');
    if (name && !name.value.trim()) { name.focus(); return; }
    if (window.jQuery && !window.gpfmStay) {
        window.gpfmStay = true;
        jQuery.ajaxPrefilter(function(options) {
            if (String(options.url).indexOf('/installedapp/update/json') < 0) return;
            options.dataFilter = function(text) {
                try {
                    var reply = JSON.parse(text);
                    if (!reply.location) return text;
                    reply.location = '${page}';
                    return JSON.stringify(reply);
                } catch (e) { return text; }
            };
        });
    }
    document.getElementById('btnDone').click();
};
</script>"""
}

def showStorage(List files) {
    Map s = storageInfo(files)
    String text = "<b>${formatBytes(s.used)}</b> used"
    if (s.free != null) {
        int percent = s.used + s.free > 0 ? Math.round(s.used * 100d / (s.used + s.free)) as int : 0
        text += ", <b>${formatBytes(s.free)}</b> available" +
            "<div style='height:10px;border-radius:5px;background:#d5dbe1;overflow:hidden;margin:6px 0'><div style='height:100%;width:${percent}%;background:#244D76'></div></div>"
    } else {
        text += " (the hub did not report how much is available)<br>"
    }
    paragraph text + "<small>Albums in this app use ${formatBytes(s.albums)}. The rest is other File Manager files.</small>"
}

def showAuthorize() {
    if (isEmpty(clientId) || isEmpty(clientSecret)) return
    href(
        name: 'authHref',
        title: state.googleRefreshToken ? 'Authorize again' : 'Authorize App',
        url: 'https://accounts.google.com/o/oauth2/v2/auth?' +
            'redirect_uri=' + REDIRECT_URL +
            '&state=' + getHubUID() + '/apps/' + app.id + '/handleAuth?access_token=' + state.accessToken +
            '&access_type=offline&prompt=consent&client_id=' + clientId.trim() +
            '&response_type=code&scope=' + URLEncoder.encode(PICKER_SCOPE, 'UTF-8'),
        description: 'Click to authorize app with Google Photos'
    )
    if (!isEmpty(state.authError)) {
        showMessage(escapeHtml(state.authError), true)
    } else if (state.googleRefreshToken) {
        showMessage("Authorized!", false)
    } else {
        showMessage("Not authorized yet", true)
    }
}

// one-time message left by a button
private void setNotice(String text, boolean isError = false) {
    state.notice = [text: text.toString(), isError: isError]
}

def showNotice() {
    Map notice = state.notice
    if (!notice) return
    showMessage(escapeHtml(notice.text), notice.isError)
    state.remove('notice')
}

def appButtonHandler(btn) {
    logDebug("appButtonHandler: ${btn}")
    if (btn == 'createAlbum') {
        createAlbum(settings.newAlbumName)
    } else if (btn == 'delCancel') {
        state.remove('confirmDelete')
    } else if (btn?.startsWith('del_')) {
        state.confirmDelete = btn.substring('del_'.length())
    } else if (btn?.startsWith('delKeep_')) {
        deleteAlbum(btn.substring('delKeep_'.length()), false)
    } else if (btn?.startsWith('delAll_')) {
        deleteAlbum(btn.substring('delAll_'.length()), true)
    }
}

// ----------------------------------------------------------------------------
// Lifecycle
// ----------------------------------------------------------------------------
def installed() {
    log.info "Google Photos File Manager installed"
    initialize()
    if (!isEmpty(settings.newAlbumName)) createAlbum(settings.newAlbumName)
}

def updated() {
    logDebug("updated")
    initialize()
}

// also runs at hub startup
def initialize(evt = null) {
    unsubscribe()
    subscribe(location, 'systemStart', 'initialize')
    startSlideshow()
    if (state.sessions) runIn(5, 'pollPicker')
}

// photos are left in File Manager
def uninstalled() {
    getChildDevices().each { deleteChildDevice(it.deviceNetworkId) }
    unschedule()
}

// ----------------------------------------------------------------------------
// OAuth
// ----------------------------------------------------------------------------
def handleAuthRedirect() {
    String error = null
    if (isEmpty(params.code)) {
        error = "Google did not authorize the app${params.error ? " (${params.error})" : ''}."
    } else {
        requestToken([code: params.code, grant_type: 'authorization_code', redirect_uri: REDIRECT_URL])
        // codes are single-use, so reloading this page fails even though the first load worked
        if (state.authError) error = state.authError
    }
    String text = error ? "${escapeHtml(error)} Return to the app and click Authorize again." : "Google Photos is connected."
    render contentType: "text/html", status: 200, data: "<!DOCTYPE html><html><head><title>Google Photos File Manager</title></head>" +
        "<body style='font-family:sans-serif;margin:2em'><p>${text}</p>" +
        "<p><a href='http://${location.hub.localIP}/installedapp/configure/${app.id}/mainPage'>Return to the app</a></p></body></html>"
}

// exchange an authorization code or refresh token for an access token
private boolean requestToken(Map grant) {
    try {
        httpPost([uri: TOKEN_URL, timeout: 30, query: [client_id: clientId?.trim(), client_secret: clientSecret?.trim()] + grant]) { resp ->
            state.googleAccessToken = resp.data.access_token as String
            state.googleTokenExpires = now() + ((resp.data.expires_in ?: 3600) as Long) * 1000L
            if (resp.data.refresh_token) state.googleRefreshToken = resp.data.refresh_token as String
        }
        state.remove('authError')
        return true
    } catch (groovyx.net.http.HttpResponseException e) {
        String body = "${e.response?.data}"
        log.error("requestToken: ${e.message}: ${body}")
        if (grant.grant_type == 'refresh_token' && body.contains('invalid_grant')) {
            // expired or revoked: only the user can fix it
            state.remove('googleRefreshToken')
            state.authError = "Google authorization has expired."
        } else {
            state.authError = "Google login failed: ${e.message}".toString()
        }
    } catch (e) {
        log.error("requestToken: ${e}")
        state.authError = "Google login failed: ${e.message}".toString()
    }
    return false
}

private Map googleHeaders() {
    if (isEmpty(state.googleRefreshToken)) throw new IllegalStateException(state.authError ?: "Not connected to Google")
    if (now() > ((state.googleTokenExpires ?: 0) as Long) - 120000L) {
        if (!requestToken([refresh_token: state.googleRefreshToken, grant_type: 'refresh_token'])) {
            throw new IllegalStateException(state.authError)
        }
    }
    return [Authorization: 'Bearer ' + state.googleAccessToken]
}

// Picker API request; throws on failure
private Map pickerApi(String method, String path, Map query = [:], boolean canRetry = true) {
    Map args = [uri: PICKER_BASE + path, headers: googleHeaders(), timeout: 30]
    Map result = [:]
    try {
        switch (method) {
            case 'POST':
                args.body = [:]
                httpPostJson(args) { resp -> result = resp.data }
                break
            case 'DELETE':
                httpDelete(args) { resp -> }
                break
            default:
                args.contentType = 'application/json'
                if (query) args.query = query
                httpGet(args) { resp -> result = resp.data }
        }
    } catch (groovyx.net.http.HttpResponseException e) {
        if (e.statusCode == 401 && canRetry) {
            state.googleTokenExpires = 0
            return pickerApi(method, path, query, false)
        }
        throw e
    }
    return result
}

// Google's own explanation when there is one (e.g. "Photos Picker API has not been used in project ...")
private String errorText(e) {
    String text = null
    try {
        text = e.response?.data?.error?.message
    } catch (ignored) {
        // not an HTTP error
    }
    return text ?: e.message ?: e.toString()
}

// ----------------------------------------------------------------------------
// Albums
// ----------------------------------------------------------------------------
def createAlbum(String name) {
    name = name?.trim()
    if (isEmpty(name)) {
        setNotice("Enter an album name first", true)
        return
    }
    try {
        List files = listHubFiles()
        List folderNames = folderNamesIn(files)
        String folder = folderNameFor(name, folderNames)
        if (isEmpty(folder)) {
            setNotice("The album name needs at least one letter (a-z) or digit", true)
            return
        }
        Map albums = state.albums ?: [:]
        if (albums.any { it.value.folder == folder }) {
            setNotice("There's already an album for folder ${folder}", true)
            return
        }
        boolean exists = folderNames.contains(folder)
        if (!exists && folder.length() > MAX_ALBUM_NAME) {
            setNotice("The album name is too long (${folder.length()} characters) - use ${MAX_ALBUM_NAME} or fewer", true)
            return
        }
        if (!exists && files.any { it.name.startsWith(FOLDER_PREFIX + folder + '_') && folderOf(it.name, folderNames) == null }) {
            setNotice("File Manager already has files starting with ${FOLDER_PREFIX}${folder}_ - use another name", true)
            return
        }
        if (!exists) saveFile(FOLDER_PREFIX + folder + MARKER_SUFFIX, "Folder created: ${new Date()}".getBytes("UTF-8"))
        String dni = UUID.randomUUID().toString()
        addChildDevice('jpage4500', CHILD_DRIVER, dni, [label: name, name: CHILD_DRIVER])
        albums[dni] = [folder: folder, index: 0, paused: false, seed: now()]
        state.albums = albums
        app.removeSetting('newAlbumName')
        getChildDevice(dni)?.sendEvent(name: 'refreshTime', value: intervalSeconds())
        showPhoto(dni, 0)
        setNotice(exists ? "Created album '${name}' from folder ${folder}" : "Created album '${name}'")
    } catch (e) {
        log.error("createAlbum: ${e}")
        setNotice("Could not create album '${name}': ${e.message}", true)
    }
}

def deleteAlbum(String dni, boolean withPhotos) {
    state.remove('confirmDelete')
    Map albums = state.albums ?: [:]
    Map info = albums[dni]
    if (info == null) return
    String label = getChildDevice(dni)?.label ?: info.folder
    endSession(dni)
    if (withPhotos) {
        try {
            List failed = photosIn(info.folder, listHubFiles())*.name.findAll { !removeFile(it) }
            if (failed) {
                setNotice("Could not delete ${countOf(failed.size(), 'photo')} of '${label}' - try again", true)
                return
            }
            // the folder goes too, unless something else is still in it
            List files = listHubFiles()
            List folderNames = folderNamesIn(files)
            if (!files.any { !isMarker(it.name) && folderOf(it.name, folderNames) == info.folder }) {
                removeFile(FOLDER_PREFIX + info.folder + MARKER_SUFFIX)
            }
        } catch (e) {
            log.error("deleteAlbum: ${e}")
            setNotice("Could not delete the photos of '${label}': ${e.message}", true)
            return
        } finally {
            FREE_SPACE.clear()
        }
    }
    albums.remove(dni)
    state.albums = albums
    try {
        if (getChildDevice(dni)) deleteChildDevice(dni)
    } catch (e) {
        log.warn("deleteAlbum: ${e}")
    }
    setNotice("Deleted '${label}'" + (withPhotos ? " and its photos" : "; its photos are still in File Manager"))
}

// ----------------------------------------------------------------------------
// Album page (endpoints)
// ----------------------------------------------------------------------------
// Hubitat's cloud relay serves these endpoints too; only a request known to be local passes
private boolean isLocalRequest() {
    return request?.requestSource == 'local'
}

private renderJson(Map json, int status = 200) {
    render status: status, contentType: "application/json", data: JsonOutput.toJson(json)
}

// run an action for the album in the request
private withAlbum(String dni, Closure action) {
    if (!isLocalRequest()) return renderJson([error: "Available on the local network only"], 403)
    if (!state.albums?.get(dni) || !getChildDevice(dni)) return renderJson([error: "This album no longer exists"], 404)
    try {
        return renderJson(action())
    } catch (e) {
        log.error("${getChildDevice(dni)?.label}: ${e}: ${errorText(e)}")
        return renderJson([error: errorText(e)], 500)
    }
}

def albumPage() {
    if (!isLocalRequest()) {
        return render(status: 403, contentType: "text/plain", data: "Available on the local network only")
    }
    render status: 200, contentType: "text/html", data: ALBUM_HTML
}

def albumStatus() {
    String dni = params.album
    return withAlbum(dni) {
        Map info = state.albums[dni]
        Map session = state.sessions?.get(dni)
        Map batch = IMPORTS[dni]
        List files = listHubFiles()
        return [
            name     : getChildDevice(dni).label,
            photos   : photosIn(info.folder, files).collect { [name: it.name, title: titleOf(it.name, info.folder), size: sizeOf(it)] },
            storage  : storageInfo(files),
            connected: !isEmpty(state.googleRefreshToken),
            picking  : session?.status == 'open' ? session.pickerUri : null,
            importing: session?.status == 'importing' ? [done: batch?.done ?: 0, total: batch?.total ?: 0] : null,
            result   : now() - ((info.resultAt ?: 0) as Long) < 600000L ? info.result : null
        ]
    }
}

def pickPhotos() {
    String dni = request.JSON?.album
    return withAlbum(dni) {
        if (state.sessions?.get(dni)?.status == 'importing') throw new IllegalStateException("Photos are still being added")
        endSession(dni)
        Map resp = pickerApi('POST', '/sessions')
        // autoclose: Google closes the picker window when the user is done
        String uri = "${resp.pickerUri}/autoclose"
        int poll = parseDurationSec(resp.pollingConfig?.pollInterval, 5)
        Map sessions = state.sessions ?: [:]
        sessions[dni] = [
            id       : resp.id as String,
            status   : 'open',
            pickerUri: uri,
            poll     : poll,
            deadline : now() + parseDurationSec(resp.pollingConfig?.timeoutIn, 600) * 1000L
        ]
        state.sessions = sessions
        setResult(dni, null)
        runIn(poll, 'pollPicker')
        return [pickerUri: uri]
    }
}

def cancelPick() {
    String dni = request.JSON?.album
    return withAlbum(dni) {
        Map batch = IMPORTS[dni]
        endSession(dni)
        if (batch) {
            setResult(dni, "Stopped. ${summaryOf(batch)}")
            showPhoto(dni, 0)
        }
        return [ok: true]
    }
}

def deletePhotos() {
    String dni = request.JSON?.album
    List names = request.JSON?.names ?: []
    return withAlbum(dni) {
        // only photos of this album, whatever was asked for
        List photos = photosIn(state.albums[dni].folder, listHubFiles())*.name.findAll { names.contains(it) }
        List failed = photos.findAll { !removeFile(it) }
        FREE_SPACE.clear()
        log.info("deletePhotos: ${getChildDevice(dni).label}: deleted ${photos.size() - failed.size()} of ${names.size()}")
        showPhoto(dni, 0)
        if (failed) throw new IllegalStateException("Could not delete ${countOf(failed.size(), 'photo')}")
        return [deleted: photos.size()]
    }
}

// ----------------------------------------------------------------------------
// Picker session: open -> (user picks) -> importing -> removed
// ----------------------------------------------------------------------------
private void endSession(String dni) {
    IMPORTS.remove(dni)
    Map sessions = state.sessions ?: [:]
    Map session = sessions.remove(dni)
    if (session == null) return
    state.sessions = sessions
    try {
        pickerApi('DELETE', "/sessions/${session.id}")
    } catch (e) {
        logDebug("endSession: ${e}")
    }
}

// message shown on the album page for the next few minutes
private void setResult(String dni, String text) {
    Map albums = state.albums ?: [:]
    if (albums[dni] == null) return
    albums[dni].result = text?.toString()
    albums[dni].resultAt = now()
    state.albums = albums
}

// check every open session; one handler for all albums, as runIn() replaces an earlier job of the same name
def pollPicker() {
    int next = 0
    (state.sessions ?: [:]).keySet().toList().each { String dni ->
        Map sessions = state.sessions
        Map session = sessions[dni]
        if (session.status != 'open') return
        if (now() > (session.deadline as Long)) {
            log.info("pollPicker: ${dni}: nothing picked in time")
            endSession(dni)
            return
        }
        try {
            if (pickerApi('GET', "/sessions/${session.id}").mediaItemsSet) {
                session.status = 'importing'
                state.sessions = sessions
                return
            }
        } catch (e) {
            log.warn("pollPicker: ${e}: ${errorText(e)}")
            if (isEmpty(state.googleRefreshToken)) {
                endSession(dni)
                setResult(dni, errorText(e))
                return
            }
        }
        int poll = (session.poll ?: 5) as int
        next = next ? Math.min(next, poll) : poll
    }
    if (next) runIn(next, 'pollPicker')
    if (state.sessions?.any { it.value.status == 'importing' }) runInMillis(100, 'importNext')
}

// save one photo per run, so other events get a turn in between
def importNext() {
    Map sessions = state.sessions ?: [:]
    String dni = sessions.find { it.value.status == 'importing' }?.key
    if (dni == null) return
    Map batch = IMPORTS[dni]
    try {
        if (batch == null) {
            batch = startImport(dni)
            IMPORTS[dni] = batch
        } else if (batch.queue && now() - batch.readAt > PHOTO_URL_MS) {
            // get fresh URLs for the photos still to do
            List waiting = batch.queue*.id
            batch.queue = pickedItems(sessions[dni].id).findAll { waiting.contains(it.id) }
            batch.readAt = now()
        }
    } catch (e) {
        log.error("importNext: could not read the selected photos: ${e}: ${errorText(e)}")
        int tries = ((sessions[dni].tries ?: 0) as int) + 1
        sessions[dni].tries = tries
        state.sessions = sessions
        if (tries >= 3) {
            endSession(dni)
            setResult(dni, "Could not read the selected photos: ${errorText(e)}")
        }
        runIn(10, 'importNext')
        return
    }
    if (batch.queue) {
        importPhoto(dni, batch, batch.queue.remove(0))
        batch.done = batch.done + 1
    }
    if (!batch.queue) {
        endSession(dni)
        setResult(dni, summaryOf(batch))
        log.info("importNext: ${getChildDevice(dni)?.label}: ${summaryOf(batch)}")
        FREE_SPACE.clear()
        showPhoto(dni, 0)
    }
    runInMillis(250, 'importNext')
}

private Map startImport(String dni) {
    List items = pickedItems(state.sessions[dni].id)
    List photos = items.findAll { it.isPhoto }.sort { it.taken ?: '' }
    String folder = state.albums[dni].folder
    FREE_SPACE.clear()
    log.info("startImport: ${getChildDevice(dni)?.label}: ${countOf(photos.size(), 'photo')}")
    return [
        queue : photos,
        total : photos.size(),
        done  : 0,
        added : 0,
        had   : 0,
        failed: 0,
        noRoom: 0,
        videos: items.size() - photos.size(),
        free  : freeSpace(),
        readAt: now(),
        ids   : photosIn(folder, listHubFiles()).collect { idPartOf(it.name) }
    ]
}

private List pickedItems(String sessionId) {
    List items = []
    String pageToken = null
    for (int page = 0; page < 100; page++) {
        Map query = [sessionId: sessionId, pageSize: 100]
        if (pageToken) query.pageToken = pageToken
        Map resp = pickerApi('GET', '/mediaItems', query)
        resp.mediaItems?.each {
            items << [
                id      : it.id as String,
                taken   : it.createTime as String,
                isPhoto : it.type == 'PHOTO' || "${it.mediaFile?.mimeType}".startsWith('image/'),
                baseUrl : it.mediaFile?.baseUrl as String,
                filename: it.mediaFile?.filename as String
            ]
        }
        pageToken = resp.nextPageToken
        if (!pageToken) break
    }
    return items
}

private void importPhoto(String dni, Map batch, Map item) {
    String idPart = idPartFor(item.id)
    if (batch.ids.contains(idPart)) {
        batch.had = batch.had + 1
        return
    }
    try {
        byte[] bytes = downloadPhoto(item.baseUrl)
        String type = imageType(bytes)
        if (type == null) throw new IllegalStateException("not an image (${bytes?.length ?: 0} bytes)")
        long reserve = ((settings.reserveMb == null ? 100 : settings.reserveMb) as Long) * 1024L * 1024L
        if (batch.free != null && batch.free - bytes.length < reserve) {
            log.warn("importPhoto: stopping, free space would drop below ${formatBytes(reserve)}")
            batch.noRoom = batch.queue.size() + 1
            batch.queue = []
            return
        }
        String name = "${FOLDER_PREFIX}${state.albums[dni].folder}_${photoNameFor(item.filename, item.taken)}-${idPart}.${type}"
        saveFile(name, bytes)
        batch.ids << idPart
        batch.added = batch.added + 1
        if (batch.free != null) batch.free = batch.free - bytes.length
        logDebug("importPhoto: ${name}, ${formatBytes(bytes.length)}, ${batch.queue.size()} left")
    } catch (e) {
        log.error("importPhoto: ${item.filename}: ${e}")
        batch.failed = batch.failed + 1
    }
}

private byte[] downloadPhoto(String baseUrl, boolean canRetry = true) {
    int size = (maxSize ?: 1920) as int
    byte[] bytes = null
    try {
        // a sized URL also makes Google convert formats a browser can't show (HEIC)
        httpGet([uri: "${baseUrl}=w${size}-h${size}", headers: googleHeaders(), contentType: 'application/octet-stream', timeout: 60]) { resp ->
            bytes = readResponseBytes(resp)
        }
    } catch (groovyx.net.http.HttpResponseException e) {
        if (e.statusCode != 401 || !canRetry) throw e
        state.googleTokenExpires = 0
        return downloadPhoto(baseUrl, false)
    }
    return bytes
}

private String summaryOf(Map batch) {
    List parts = ["${countOf(batch.added, 'photo')} added"]
    if (batch.had) parts << "${batch.had} already in the album"
    if (batch.videos) parts << "${countOf(batch.videos, 'video')} skipped"
    if (batch.failed) parts << "${batch.failed} failed (see logs)"
    if (batch.noRoom) parts << "${batch.noRoom} not added: File Manager is almost full"
    return parts.join(', ')
}

// ----------------------------------------------------------------------------
// Slideshow (per child)
// ----------------------------------------------------------------------------
private int intervalSeconds() {
    int interval = (refreshInterval ?: 60) as int
    return Math.max(5, refreshUnits == 'minutes' ? interval * 60 : interval)
}

private void startSlideshow() {
    int seconds = intervalSeconds()
    getChildDevices().each { it.sendEvent(name: 'refreshTime', value: seconds) }
    runIn(seconds, 'tick')
    // picks up a changed hub IP address
    (state.albums ?: [:]).keySet().toList().each { showPhoto(it, 0) }
}

def tick() {
    runIn(intervalSeconds(), 'tick')
    List playing = (state.albums ?: [:]).findAll { !it.value.paused }.keySet().toList()
    if (!playing) return
    try {
        List files = listHubFiles()
        playing.each { showPhoto(it, 1, files) }
    } catch (e) {
        log.warn("tick: ${e}")
    }
}

// Called by a child device. Runs as a job of its own: singleThreaded doesn't cover calls from a device.
def childCommand(String dni, String command) {
    runInMillis(1, 'runChildCommand', [data: [dni: dni, command: command], overwrite: false])
}

def runChildCommand(data) {
    String dni = data.dni
    logDebug("runChildCommand: ${dni}: ${data.command}")
    Map albums = state.albums ?: [:]
    if (albums[dni] == null) return
    switch (data.command) {
        case 'next':
            showPhoto(dni, 1)
            break
        case 'previous':
            showPhoto(dni, -1)
            break
        case 'pause':
            albums[dni].paused = true
            state.albums = albums
            break
        case 'resume':
            albums[dni].paused = false
            state.albums = albums
            showPhoto(dni, 1)
            break
        case 'removed':
            endSession(dni)
            albums.remove(dni)
            state.albums = albums
            break
    }
}

// step: 1 = next, -1 = previous, 0 = current photo again
private void showPhoto(String dni, int step, List files = null) {
    Map albums = state.albums ?: [:]
    Map info = albums[dni]
    def child = getChildDevice(dni)
    if (info == null || child == null) return
    List order
    try {
        order = slideOrder(photosIn(info.folder, files ?: listHubFiles())*.name, info.seed)
    } catch (e) {
        log.warn("showPhoto: ${e}")
        return
    }
    if (order.isEmpty()) {
        info.remove('current')
        info.index = 0
        state.albums = albums
        child.sendEvent(name: 'image', value: '<img src="" />')
        child.sendEvent(name: 'imageUrl', value: '')
        child.sendEvent(name: 'index', value: 0)
        child.sendEvent(name: 'total', value: 0)
        return
    }
    int index = order.indexOf(info.current)
    if (index >= 0) {
        index += step
    } else {
        // never shown, or deleted: the photo after it now has its position
        index = ((info.index ?: 0) as int) + (step < 0 ? -1 : 0)
    }
    if (index >= order.size()) {
        index = 0
        if (shuffle) {
            info.seed = now()
            order = slideOrder(order, info.seed)
            // don't show the last photo twice in a row
            if (order.size() > 1 && order[0] == info.current) index = 1
        }
    }
    if (index < 0) index = order.size() - 1
    info.index = index
    info.current = order[index]
    state.albums = albums

    String url = "http://${location.hub.localIP}/local/${info.current}"
    logDebug("showPhoto: ${child.label}: ${index + 1}/${order.size()} ${info.current}")
    child.sendEvent(name: 'image', value: '<div style="box-sizing: content-box"><img style="height: 100%; width: 100%; object-fit: contain" src="' + url + '" /></div>')
    child.sendEvent(name: 'imageUrl', value: url)
    child.sendEvent(name: 'mediaType', value: 'photo')
    child.sendEvent(name: 'index', value: index + 1)
    child.sendEvent(name: 'total', value: order.size())
}

// by name, or shuffled the same way until the seed changes
private List slideOrder(List names, seed) {
    List order = names.sort(false)
    if (shuffle) Collections.shuffle(order, new Random((seed ?: 0) as Long))
    return order
}

// ----------------------------------------------------------------------------
// Files
// ----------------------------------------------------------------------------
// throws on failure, so that is never mistaken for an empty album
private List listHubFiles() {
    def files = getHubFiles()
    if (files == null) throw new IllegalStateException("The hub did not list its files")
    return files.findAll { it.type == null || it.type == 'file' }
}

// Folder marker: folder_<name>_folder.marker
static boolean isMarker(String name) {
    return name.length() > FOLDER_PREFIX.length() + MARKER_SUFFIX.length() && name.startsWith(FOLDER_PREFIX) && name.endsWith(MARKER_SUFFIX)
}

static List folderNamesIn(List files) {
    return files.findAll { isMarker(it.name) }.collect { it.name.substring(FOLDER_PREFIX.length(), it.name.length() - MARKER_SUFFIX.length()) }
}

// Folder of a file (longest match), or null
static String folderOf(String fileName, List folderNames) {
    List matches = folderNames.findAll { fileName.startsWith(FOLDER_PREFIX + it + '_') }
    return matches ? matches.max { it.length() } : null
}

// Images in a folder, by name
private List photosIn(String folder, List files, List folderNames = null) {
    // the album's own folder counts even if its marker was deleted
    List folders = (folderNames ?: folderNamesIn(files)) + [folder]
    String prefix = FOLDER_PREFIX + folder + '_'
    return files.findAll {
        it.name.startsWith(prefix) && IMAGE_TYPES.contains(it.name.tokenize('.').last().toLowerCase()) && folderOf(it.name, folders) == folder
    }.sort { it.name }
}

// Folder for a new album: an existing one of that name, or a name File Manager+ allows (no '_')
static String folderNameFor(String name, List folderNames) {
    String dotted = name.trim().replaceAll(/\s+/, '.')
    if (folderNames.contains(dotted)) return dotted
    return dotted.replaceAll(/[^A-Za-z0-9.-]+/, '-').replaceAll(/^[.-]+|[.-]+$/, '')
}

// Name for a picked photo: date taken + original name, e.g. 2023-08-06-160257-IMG-0001
private String photoNameFor(String filename, String taken) {
    String base = (filename ?: '').replaceAll(/\.[^.]*$/, '').replaceAll(/[^A-Za-z0-9]+/, '-').replaceAll(/^-+|-+$/, '')
    if (base.length() > 60) base = base.substring(0, 60)
    return [dateTaken(taken), base ?: 'photo'].findAll { it }.join('-')
}

// Google's date (2023-08-06T20:02:57Z, sometimes with fractions of a second) in the hub's time zone, or null
private String dateTaken(String taken) {
    if (taken == null || taken.length() < 19) return null
    try {
        Date date = Date.parse("yyyy-MM-dd'T'HH:mm:ss Z", taken.substring(0, 19) + ' +0000')
        return date.format('yyyy-MM-dd-HHmmss', location.timeZone ?: TimeZone.getTimeZone('UTC'))
    } catch (e) {
        log.warn("dateTaken: ${taken}: ${e}")
        return null
    }
}

// The end of a photo's file name comes from its Google id. It keeps photos taken in the same second apart, and shows
// that a photo is already in the album when it's picked again.
static String idPartFor(String id) {
    return Integer.toHexString(id.hashCode()).padLeft(8, '0')
}

static String idPartOf(String fileName) {
    return fileName.substring(0, fileName.lastIndexOf('.')).tokenize('-').last()
}

static String titleOf(String name, String folder) {
    return name.substring((FOLDER_PREFIX + folder + '_').length())
}

// Extension from the file's first bytes, or null if it isn't an image
static String imageType(byte[] b) {
    if (b == null || b.length < 12) return null
    if (b[0] == (byte) 0xFF && b[1] == (byte) 0xD8) return 'jpg'
    if (b[0] == (byte) 0x89 && b[1] == (byte) 0x50) return 'png'
    String start = new String(b, 0, 12, 'ISO-8859-1')
    if (start.startsWith('GIF8')) return 'gif'
    if (start.startsWith('RIFF') && start.endsWith('WEBP')) return 'webp'
    return null
}

static long sizeOf(file) {
    return (file.size ?: 0).toString().toLong()
}

static long totalSize(List files) {
    long total = 0
    files.each { total += sizeOf(it) }
    return total
}

private void saveFile(String name, byte[] bytes) {
    for (int i = 1; i <= 3; i++) {
        try {
            uploadHubFile(name, bytes)
            return
        } catch (e) {
            log.warn("saveFile: ${name} (${i}/3): ${e}")
            if (i == 3) {
                // a failed write can leave part of a file behind
                removeFile(name)
                throw e
            }
            pauseExecution(500)
        }
    }
}

private boolean removeFile(String name) {
    for (int i = 1; i <= 3; i++) {
        try {
            deleteHubFile(name)
            return true
        } catch (e) {
            log.warn("removeFile: ${name} (${i}/3): ${e}")
            pauseExecution(500)
        }
    }
    return false
}

private Map storageInfo(List files) {
    long albums = 0
    List folderNames = folderNamesIn(files)
    state.albums?.each { dni, info -> albums += totalSize(photosIn(info.folder, files, folderNames)) }
    return [used: totalSize(files), free: freeSpace(), albums: albums]
}

// Free bytes for File Manager, or null if unknown. Only the hub's own File Manager page has this.
private Long freeSpace() {
    if (FREE_SPACE.at && now() - FREE_SPACE.at < 15000) return FREE_SPACE.bytes
    try {
        httpGet([uri: 'http://127.0.0.1:8080/hub/fileManager/json', contentType: 'application/json', timeout: 10]) { resp ->
            FREE_SPACE.bytes = resp.data.freeSpace.toString().toLong()
            FREE_SPACE.at = now()
        }
        return FREE_SPACE.bytes
    } catch (e) {
        log.warn("freeSpace: ${e}")
        return null
    }
}

// ----------------------------------------------------------------------------
// Utilities
// ----------------------------------------------------------------------------
// google.protobuf.Duration serializes like "5s" / "300s"
private int parseDurationSec(dur, int fallback) {
    def m = ("${dur ?: ''}" =~ /([0-9.]+)/)
    return m.find() ? Math.max(1, (m.group(1) as BigDecimal).intValue()) : fallback
}

// NOTE: Hubitat's sandbox blocks ClassExpressions like java.io.InputStream; use duck typing only
private byte[] readResponseBytes(resp) {
    def d = resp?.data
    if (d == null) return null
    if (d instanceof String) return d.getBytes("ISO-8859-1")
    try {
        ByteArrayOutputStream bos = new ByteArrayOutputStream()
        byte[] buf = new byte[8192]
        int n = d.read(buf)
        while (n != -1) {
            bos.write(buf, 0, n)
            n = d.read(buf)
        }
        return bos.toByteArray()
    } catch (e) {
        // not a stream: already a byte array
        return d as byte[]
    }
}

static String formatBytes(bytes) {
    double mb = (bytes as Long) / 1048576d
    if (mb >= 1024) return String.format('%.1f GB', mb / 1024d)
    return mb >= 10 ? "${Math.round(mb)} MB" : String.format('%.1f MB', mb)
}

static String countOf(count, String noun) {
    return "${count} ${noun}${count == 1 ? '' : 's'}"
}

static String escapeHtml(text) {
    return "${text ?: ''}".replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace('"', '&quot;').replace("'", '&#39;')
}

static String header(text) {
    return "<div style='color:#ffffff;font-weight: bold;background-color:#244D76FF;padding-top: 10px;padding-bottom: 10px;border: 1px solid #000000;box-shadow: 2px 3px #8B8F8F;border-radius: 10px'><image style='padding: 0px 10px 0px 10px;' src=https://raw.githubusercontent.com/jpage4500/hubitat-drivers/master/google-photos-filemanager/logo.png width='40'> ${text}</div>"
}

static boolean isEmpty(text) {
    return text == null || text.toString().isEmpty()
}

def showMessage(text, boolean isError) {
    if (!isEmpty(text)) {
        paragraph("<p style='color:${isError ? 'red' : 'green'}; font-weight: bold'>${text}</p>")
    }
}

// ----------------------------------------------------------------------------
// Album page. No backslashes in here: Groovy would process them.
// ----------------------------------------------------------------------------
@Field static final String ALBUM_HTML = '''<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Album</title>
<style>
:root { color-scheme: light dark; --bg: #f3f5f7; --card: #fff; --text: #1c2733; --dim: #5d6b79; --line: #d5dbe1; --accent: #244d76; --on-accent: #fff; --danger: #b3261e; }
@media (prefers-color-scheme: dark) { :root { --bg: #12171c; --card: #1c232a; --text: #e6ebf0; --dim: #98a5b2; --line: #323c46; --accent: #8db8e2; --on-accent: #10202f; --danger: #f2a19b; } }
* { box-sizing: border-box; }
[hidden] { display: none !important; }
body { margin: 0; background: var(--bg); color: var(--text); font: 15px/1.45 system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; }
header { position: sticky; top: 0; z-index: 1; background: var(--card); border-bottom: 1px solid var(--line); padding: 12px 16px; }
.row { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; }
h1 { font-size: 20px; margin: 0; overflow-wrap: anywhere; }
.dim { color: var(--dim); }
.grow { flex: 1; }
button { font: inherit; min-height: 40px; padding: 0 16px; border-radius: 6px; border: 1px solid var(--line); background: transparent; color: var(--text); cursor: pointer; }
button.primary { background: var(--accent); border-color: var(--accent); color: var(--on-accent); }
button.danger { border-color: var(--danger); color: var(--danger); }
button:disabled { opacity: .5; cursor: default; }
button:focus-visible, input:focus-visible { outline: 3px solid var(--accent); outline-offset: 2px; }
a { color: var(--accent); }
.bar { height: 6px; border-radius: 3px; background: var(--line); overflow: hidden; margin: 10px 0 4px; }
.bar div { height: 100%; width: 0; background: var(--accent); }
#storage { font-size: 13px; }
#message { margin-top: 10px; padding: 10px 12px; border: 1px solid var(--line); border-radius: 6px; }
#message.error { border-color: var(--danger); color: var(--danger); }
#grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(150px, 1fr)); gap: 8px; padding: 16px; }
.photo { position: relative; aspect-ratio: 1; border-radius: 6px; overflow: hidden; background: var(--line); }
.photo button { display: block; width: 100%; height: 100%; padding: 0; border: 0; border-radius: 0; }
.photo button:focus-visible { outline-offset: -3px; }
.photo img { width: 100%; height: 100%; object-fit: cover; display: block; }
.photo label { position: absolute; top: 0; left: 0; padding: 10px; cursor: pointer; }
.photo input { display: block; width: 22px; height: 22px; margin: 0; accent-color: #244d76; }
.photo.selected { outline: 4px solid var(--accent); outline-offset: -4px; }
.photo.selected img { opacity: .6; }
#empty { padding: 64px 16px; text-align: center; }
dialog { width: 100vw; height: 100vh; height: 100dvh; max-width: none; max-height: none; margin: 0; padding: 0; border: 0; background: #000; color: #fff; }
dialog img { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: contain; }
dialog .row { position: absolute; left: 0; right: 0; bottom: 0; padding: 12px 16px; background: rgba(0, 0, 0, .65); }
dialog button { color: #fff; border-color: #888; }
dialog button.danger { color: #ffb4ab; border-color: #ffb4ab; }
dialog button:focus-visible { outline-color: #fff; }
#caption { overflow-wrap: anywhere; font-size: 13px; }
@media (max-width: 600px) { #caption { order: -1; flex-basis: 100%; } dialog button { padding: 0 12px; } }
</style>
</head>
<body>
<header>
  <div class="row">
    <h1 id="name">&nbsp;</h1>
    <span class="dim" id="count"></span>
    <span class="grow"></span>
    <button id="clear" hidden>Clear selection</button>
    <button id="remove" class="danger" hidden></button>
    <button id="selectAll" hidden>Select all</button>
    <button id="add" class="primary" disabled>Add photos</button>
  </div>
  <div class="bar" id="storageBar" hidden><div></div></div>
  <div class="dim" id="storage"></div>
  <div id="message" role="status" hidden>
    <div class="row"><span id="messageText" class="grow"></span><button id="cancel" hidden></button></div>
    <div class="bar" id="progress" hidden><div></div></div>
  </div>
</header>
<main>
  <div id="grid"></div>
  <p id="empty" class="dim" hidden>No photos yet. Use Add photos to pick some from Google Photos.</p>
</main>
<dialog id="viewer">
  <img id="full" alt="">
  <div class="row">
    <button id="prev">Previous</button>
    <button id="next">Next</button>
    <span id="caption" class="grow"></span>
    <button id="removeOne" class="danger">Delete</button>
    <button id="close">Close</button>
  </div>
</dialog>
<script>
const query = new URLSearchParams(location.search);
const album = query.get('album');
const token = query.get('access_token');
const $ = id => document.getElementById(id);
const selected = new Set();
let data = null;
let shown = '';       // photo names in the grid
let viewing = null;   // photo open in the viewer
let error = null;     // last failure, until the next action
let timer = null;

function size(bytes) {
  const mb = bytes / 1048576;
  return mb >= 1024 ? (mb / 1024).toFixed(1) + ' GB' : mb.toFixed(mb >= 10 ? 0 : 1) + ' MB';
}
function photos(n) { return n + (n === 1 ? ' photo' : ' photos'); }

async function call(path, body) {
  const url = path + '?access_token=' + encodeURIComponent(token) + '&album=' + encodeURIComponent(album);
  const options = body ? { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ album, ...body }) } : { cache: 'no-store' };
  let json;
  try {
    json = await (await fetch(url, options)).json();
  } catch (e) {
    throw new Error('No answer from the hub');
  }
  if (json.error) throw new Error(typeof json.error === 'string' ? json.error : 'The hub refused the request');
  return json;
}

async function refresh() {
  clearTimeout(timer);
  let failed = false;
  try {
    data = await call('status');
    if (error && error.fromRefresh) error = null;
  } catch (e) {
    failed = true;
    error = { text: e.message, fromRefresh: true };
  }
  render();
  clearTimeout(timer);
  const busy = data && (data.picking || data.importing);
  if (busy || failed) timer = setTimeout(refresh, failed ? 10000 : 2000);
}

function render() {
  renderMessage();
  if (!data) return;
  document.title = data.name;
  $('name').textContent = data.name;
  const total = data.photos.reduce((sum, p) => sum + p.size, 0);
  $('count').textContent = photos(data.photos.length) + ', ' + size(total);
  $('add').disabled = !!data.importing;
  $('empty').hidden = data.photos.length > 0;

  const s = data.storage;
  $('storage').textContent = 'File Manager: ' + size(s.used) + ' used' + (s.free === null ? '' : ', ' + size(s.free) + ' available');
  $('storageBar').hidden = s.free === null;
  if (s.free !== null) $('storageBar').firstChild.style.width = (100 * s.used / (s.used + s.free || 1)) + '%';

  const names = data.photos.map(p => p.name).join('/');
  if (names !== shown) {
    shown = names;
    const have = new Set(data.photos.map(p => p.name));
    [...selected].filter(n => !have.has(n)).forEach(n => selected.delete(n));
    // keep existing tiles: rebuilding would reload every image each time a photo is added
    const tiles = new Map([...$('grid').children].map(t => [t.dataset.name, t]));
    $('grid').replaceChildren(...data.photos.map(p => tiles.get(p.name) || tile(p)));
  }
  renderSelection();
}

function renderMessage() {
  let text = '', cancel = '', progress = null, link = null;
  if (error) {
    text = error.text;
  } else if (data && data.importing) {
    const i = data.importing;
    text = i.total ? 'Adding photos: ' + i.done + ' of ' + i.total : 'Reading your selection...';
    progress = i.total ? i.done / i.total : 0;
    cancel = 'Stop';
  } else if (data && data.picking) {
    text = 'Pick photos in the Google Photos window, then click Done there. ';
    link = data.picking;
    cancel = 'Cancel';
  } else if (data && !data.connected) {
    text = 'To add photos, connect to Google in the Hubitat app first.';
  } else if (data && data.result) {
    text = data.result;
  }
  $('message').hidden = !text;
  $('message').className = error ? 'error' : '';
  if ($('messageText').dataset.key !== text + link) {
    $('messageText').dataset.key = text + link;
    $('messageText').textContent = text;
    if (link) {
      const a = document.createElement('a');
      a.href = link;
      a.target = '_blank';
      a.textContent = 'Window did not open?';
      $('messageText').append(a);
    }
  }
  $('cancel').hidden = !cancel;
  $('cancel').textContent = cancel;
  $('progress').hidden = progress === null;
  $('progress').firstChild.style.width = 100 * (progress || 0) + '%';
}

function tile(photo) {
  const div = document.createElement('div');
  div.className = 'photo';
  div.dataset.name = photo.name;
  const open = document.createElement('button');
  open.setAttribute('aria-label', 'View ' + photo.title);
  open.onclick = () => view(photo.name);
  const img = document.createElement('img');
  img.loading = 'lazy';
  img.decoding = 'async';
  img.alt = '';
  img.src = '/local/' + encodeURIComponent(photo.name);
  open.append(img);
  const label = document.createElement('label');
  const box = document.createElement('input');
  box.type = 'checkbox';
  box.setAttribute('aria-label', 'Select ' + photo.title);
  box.onchange = () => { box.checked ? selected.add(photo.name) : selected.delete(photo.name); renderSelection(); };
  label.append(box);
  div.append(open, label);
  return div;
}

function renderSelection() {
  const n = selected.size;
  for (const t of $('grid').children) {
    const on = selected.has(t.dataset.name);
    t.classList.toggle('selected', on);
    t.querySelector('input').checked = on;
  }
  $('remove').hidden = $('clear').hidden = !n;
  $('remove').textContent = 'Delete ' + photos(n);
  $('selectAll').hidden = !n || n === data.photos.length;
}

function view(name) {
  const i = data.photos.findIndex(p => p.name === name);
  if (i < 0) return $('viewer').close();
  viewing = name;
  const p = data.photos[i];
  $('full').src = '/local/' + encodeURIComponent(name);
  $('full').alt = p.title;
  $('caption').textContent = (i + 1) + ' of ' + data.photos.length + ' - ' + p.title + ' - ' + size(p.size);
  if (!$('viewer').open) $('viewer').showModal();
}
function step(by) {
  const n = data.photos.length;
  const i = data.photos.findIndex(p => p.name === viewing);
  if (n) view(data.photos[(i + by + n) % n].name);
}

async function remove(names) {
  if (!confirm('Delete ' + photos(names.length) + ' from the hub? The originals stay in Google Photos.')) return false;
  error = null;
  try {
    await call('delete', { names });
  } catch (e) {
    error = { text: e.message };
  }
  await refresh();
  return !error;
}

$('add').onclick = async () => {
  error = null;
  // opened before the request: browsers block windows that aren't opened directly by a click
  const win = window.open('', 'gp_picker', 'width=960,height=760');
  $('add').disabled = true;
  try {
    const { pickerUri } = await call('pick', {});
    if (win) win.location = pickerUri;
  } catch (e) {
    if (win) win.close();
    error = { text: e.message };
  }
  refresh();
};
$('cancel').onclick = async () => {
  try { await call('cancel', {}); } catch (e) { error = { text: e.message }; }
  refresh();
};
$('clear').onclick = () => { selected.clear(); renderSelection(); };
$('selectAll').onclick = () => { data.photos.forEach(p => selected.add(p.name)); renderSelection(); };
$('remove').onclick = () => remove([...selected]);
$('prev').onclick = () => step(-1);
$('next').onclick = () => step(1);
$('close').onclick = () => $('viewer').close();
$('removeOne').onclick = async () => {
  const i = data.photos.findIndex(p => p.name === viewing);
  if (!await remove([viewing])) return;
  data.photos.length ? view(data.photos[Math.min(i, data.photos.length - 1)].name) : $('viewer').close();
};
$('viewer').onkeydown = e => {
  if (e.key === 'ArrowLeft') step(-1);
  if (e.key === 'ArrowRight') step(1);
};
// photos may have been changed elsewhere in the meantime
document.addEventListener('visibilitychange', () => { if (!document.hidden) refresh(); });
refresh();
</script>
</body>
</html>
'''
