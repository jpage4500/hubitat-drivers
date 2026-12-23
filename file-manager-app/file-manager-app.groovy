import groovy.json.JsonOutput
import groovy.transform.Field
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException

definition(
    name: "File Manager+",
    namespace: "jpage4500",
    author: "Joe Page",
    description: "File manager for Hubitat with multiple upload, delete, and folder support",
    oauth: true,
    iconUrl: '',
    iconX2Url: '',
    iconX3Url: ''
)

preferences {
    page(name: "mainPage", install: true, uninstall: true) {
        section() {
            if (!state.accessToken) {
                paragraph "Please click 'Done' to initialize the app and create an access token.\n\nThen re-open the app to view File Manager+ link"
            } else {
                href(
                    title: 'View File Manager+',
                    url: "${getFullLocalApiServerUrl()}/dashboard?access_token=${state.accessToken}"
                )

                paragraph "<a target=_blank href=${getFullLocalApiServerUrl()}/dashboard?access_token=${state.accessToken}>Open in new tab</a>"

                // NOTE: cloud endpoint has a limit to how much data can be returned (128k??)
                //href(
                //    title      : 'View File Manager+ (cloud)',
                //    url        : "${getFullApiServerUrl()}/dashboard?access_token=${state.accessToken}",
                //    description: 'View File Manager+',
                //)

                paragraph "Access Token: ${state.accessToken}"
                paragraph "App ID: ${app.id}"
            }
        }
        section("Preferences") {
            input name: "maxFileSize", type: "number", title: "Max upload file size (MB)", defaultValue: 10, range: "1..100"
            input name: "debugOutput", type: "bool", title: "Enable Debug Logging?", defaultValue: false, submitOnChange: true
        }
    }
}

mappings {
    path("/dashboard") {
        action:
        [GET: "dashboard"]
    }
    path("/files") {
        action:
        [GET: "listFiles"]
    }
    path("/upload") {
        action:
        [POST: "uploadFile"]
    }
    path("/delete") {
        action:
        [POST: "deleteFile"]
    }
    path("/download/:filename") {
        action:
        [GET: "downloadFile"]
    }
    path("/folders") {
        action:
        [GET: "listFolders"]
    }
    path("/create-folder") {
        action:
        [POST: "createFolder"]
    }
    path("/delete-folder") {
        action:
        [POST: "deleteFolder"]
    }
    path("/move-file") {
        action:
        [POST: "moveFile"]
    }
    path("/rename") {
        action:
        [POST: "renameFile"]
    }
}

@Field static String FOLDER_PREFIX = "folder_"
@Field static String FOLDER_NAME_SUFFIX = "_folder.marker"
@Field static String DASHBOARD_FILENAME = "file-manager-dashboard.html"
@Field static String LOCAL_ONLY_MESSAGE = "File Manager+ is available on the local network only"
@Field static String NAME_RULE = "letters, digits, '.', '-' and '_', not starting with '.'"
@Field static String FOLDER_NAME_RULE = "letters, digits, '.' and '-', not starting with '.'"

def installed() {
    logDebug("File Manager App installed")
    initialize()
}

def updated() {
    logDebug("File Manager App updated")
    initialize()
}

def initialize() {
    state.showHiddenFiles = showHiddenFiles ?: false
    state.fileTypes = fileTypes ?: ""
    state.sortOrder = "name"
    state.sortDirection = "asc"

    if (state.accessToken == null) createAccessToken()
}

// Used instead of spaces in filenames/folders for Hubitat compatibility
def getSpaceChar() { return '.' }

// The stored files, without the hub's own File Manager folders (app code cannot reach their files).
// Throws when the hub cannot list them: a decision to write or delete must not rest on an empty list.
List listHubFiles() {
    def files = getHubFiles()
    if (files == null) throw new IllegalStateException("The hub did not list its files")
    return files.findAll { it.type == null || it.type == 'file' }
}

// The stored files for display: an empty list when the hub cannot list them
def getAllFiles() {
    try {
        return listHubFiles()
    } catch (Exception e) {
        log.error "Error getting files: ${e.message}"
        return []
    }
}

// Filter files based on preferences
def getFilteredFiles() {
    def allFiles = getAllFiles()
    def filteredFiles = allFiles

    // Filter by hidden files
    if (!state.showHiddenFiles) {
        filteredFiles = filteredFiles.findAll { !it.name.startsWith('.') }
    }

    // Sort files
    filteredFiles = sortFiles(filteredFiles)

    return filteredFiles
}

// Sort files based on preferences
def sortFiles(files) {
    def sortedFiles = files.sort { a, b ->
        def result = 0
        switch (state.sortOrder) {
            case "size":
                result = (a.size ?: 0) <=> (b.size ?: 0)
                break
            case "date":
                result = (a.lastModified ?: 0) <=> (b.lastModified ?: 0)
                break
            default: // name
                result = (a.name ?: "") <=> (b.name ?: "")
                break
        }
        return state.sortDirection == "desc" ? -result : result
    }
    return sortedFiles
}

// The hub stores only these characters: uploadHubFile skips any other name without an error
static boolean isValidName(String name) {
    return name && !name.startsWith('.') && name ==~ /[A-Za-z0-9._-]+/
}

// '_' separates a folder's name from its files' names, so new folder names leave it out
static boolean isValidFolderName(String name) {
    return isValidName(name) && !name.contains('_')
}

// A folder's marker: folder_<name>_folder.marker, with a name of at least one character
static boolean isMarker(String name) {
    return name.length() > FOLDER_PREFIX.length() + FOLDER_NAME_SUFFIX.length() &&
        name.startsWith(FOLDER_PREFIX) && name.endsWith(FOLDER_NAME_SUFFIX)
}

static String markerFolder(String marker) {
    return marker.substring(FOLDER_PREFIX.length(), marker.length() - FOLDER_NAME_SUFFIX.length())
}

// Names of the folders that have a marker file
static List<String> folderNamesIn(files) {
    return files.findAll { isMarker(it.name) }.collect { markerFolder(it.name) }
}

// The folder a stored file belongs to, or null for a top-level file.
// Folder names created before '_' was refused can share a start (a, a_b): the longest match wins.
static String folderOf(String fileName, List<String> folderNames) {
    def matches = folderNames.findAll { fileName.startsWith(FOLDER_PREFIX + it + "_") }
    return matches ? matches.max { it.length() } : null
}

// The stored name of baseName in folder (null: top level), or null when that name would read as a marker
// or as a file of another folder: with old folders a and a_b, b_x.txt in a is stored as folder_a_b_x.txt, a file of a_b.
static String nameIn(String folder, String baseName, List<String> folderNames) {
    String name = folder ? FOLDER_PREFIX + folder + "_" + baseName : baseName
    return (!isMarker(name) && folderOf(name, folderNames) == folder) ? name : null
}

static String notInFolderMessage(String folder, String baseName, List<String> folderNames) {
    String name = folder ? FOLDER_PREFIX + folder + "_" + baseName : baseName
    String other = folderOf(name, folderNames)
    return other ? "${baseName} would be stored as ${name}, a file of folder ${other}" : "${name} would be read as a folder"
}

// Stored file name -> size in bytes
static Map<String, Long> sizesOf(files) {
    Map<String, Long> sizes = [:]
    files.each { sizes[it.name as String] = (it.size as String).toLong() }
    return sizes
}

// Stored name for an uploaded file: spaces become getSpaceChar(), a folder adds its prefix
String storedName(String filename, String folder) {
    String name = filename.replaceAll(' ', getSpaceChar())
    return folder ? FOLDER_PREFIX + folder.replaceAll(' ', getSpaceChar()) + "_" + name : name
}

// Copies a file to a new name and deletes the original only once the copy reads back whole.
// sizes is a listing taken by the caller (name -> size); it is updated when the copy is done.
// Returns null when done, else [status, message]; the original is kept in every failure.
def copyThenDelete(String from, String to, Map<String, Long> sizes) {
    if (sizes.containsKey(to)) return [409, "${to} already exists"]
    Long size = sizes[from]
    if (size == null) return [404, "File not found: ${from}"]
    byte[] content = size == 0 ? new byte[0] : safeDownloadHubFile(from)
    if (content == null || content.length != size) return [500, "Could not read ${from}"]
    try {
        safeUploadHubFile(to, content)
    } catch (Exception e) {
        deleteQuietly(to)
        return [500, "Could not write ${to}: ${e.message}"]
    }
    if (!readsBack(to, content.length)) {
        deleteQuietly(to)   // it did not exist before: only a bad copy goes
        return [500, "Could not write ${to}"]
    }
    try {
        safeDeleteHubFile(from)
    } catch (Exception e) {
        sizes[to] = (long) content.length
        return [500, "Copied ${from} to ${to} but could not delete ${from}: ${e.message}"]
    }
    sizes.remove(from)
    sizes[to] = (long) content.length
    return null
}

// True when the file reads back with this many bytes
boolean readsBack(String name, int length) {
    try {
        byte[] bytes = downloadHubFile(name)
        return bytes != null && bytes.length == length
    } catch (Exception e) {
        return false
    }
}

void deleteQuietly(String name) {
    try {
        deleteHubFile(name)
    } catch (Exception e) {
        log.warn "Could not delete ${name}: ${e.message}"
    }
}

// Get folders (only .marker files)
def getFolders() {
    return getAllFiles().findAll { isMarker(it.name) }.collect { file ->
        [
            name        : markerFolder(file.name),
            fullName    : file.name,
            size        : file.size,
            lastModified: file.date,
            isFolder    : true
        ]
    }.sort { it.name.toLowerCase() }
}

// Get files in a specific folder
def getFilesInFolder(String folderName) {
    def allFiles = getAllFiles()
    def folderNames = folderNamesIn(allFiles)
    def folderPrefix = "${FOLDER_PREFIX}${folderName}_"
    def folderFiles = allFiles.findAll { !isMarker(it.name) && folderOf(it.name, folderNames) == folderName }

    return folderFiles.collect { file ->
        def fileName = file.name.substring(folderPrefix.length())
        [
            name        : fileName,
            fullName    : file.name,
            size        : file.size,
            lastModified: file.date,
            folder      : folderName,
            isFolder    : false
        ]
    }
}

// Create a folder (creates a marker file)
def createFolder(String folderName) {
    try {
        def folderMarkerName = "${FOLDER_PREFIX}${folderName}${FOLDER_NAME_SUFFIX}"
        def markerContent = "Folder created: ${new Date()}"
        safeUploadHubFile(folderMarkerName, markerContent.getBytes("UTF-8"))
        log.info "Created folder: ${folderName}"
        return true
    } catch (Exception e) {
        log.error "Error creating folder ${folderName}: ${e.message}"
        return false
    }
}

// Delete a folder and all its contents
// This deletes ALL files in the folder (files with the folder's prefix), then the marker file.
// Returns the number of files deleted, or -1 when the listing or a delete failed (the marker then stays).
def deleteFolder(String folderName) {
    try {
        def allFiles = listHubFiles()
        def folderNames = folderNamesIn(allFiles)
        def marker = "${FOLDER_PREFIX}${folderName}${FOLDER_NAME_SUFFIX}"
        def folderFiles = allFiles.findAll { !isMarker(it.name) && folderOf(it.name, folderNames) == folderName }
        def failed = []
        folderFiles.each { file ->
            logDebug("Deleting file: ${file.name}")
            try {
                safeDeleteHubFile(file.name)
            } catch (Exception e) {
                failed << file.name
            }
        }
        if (failed) {
            log.error "Folder ${folderName}: could not delete ${failed}"
            return -1
        }
        if (allFiles.any { it.name == marker }) safeDeleteHubFile(marker)
        log.info "Deleted folder ${folderName} with ${folderFiles.size()} files"
        return folderFiles.size()
    } catch (Exception e) {
        log.error "Error deleting folder ${folderName}: ${e.message}"
        return -1
    }
}

// Upload file with optional folder organization
def uploadFileWithOrganization(String filename, byte[] content, String folder) {
    try {
        def finalFilename = storedName(filename, folder)
        // Check file size
        def maxFileSize = settings?.maxFileSize ? settings.maxFileSize : 10
        if (content.length > (maxFileSize * 1024 * 1024)) {
            log.error "File ${filename} exceeds maximum size of ${maxFileSize}MB"
            return false
        }
        safeUploadHubFile(finalFilename, content)
        log.info "Uploaded file: ${finalFilename} (${content.length} bytes)"
        return true
    } catch (Exception e) {
        log.error "Error uploading file ${filename}: ${e.message}"
        return false
    }
}

// API endpoint: view dashboard
def dashboard() {
    if (!isLocalRequest()) return renderResponse(403, LOCAL_ONLY_MESSAGE)
    try {
        byte[] bytes = safeDownloadHubFile(DASHBOARD_FILENAME)
        if (!bytes) {
            return renderResponse(404, "File not found: ${DASHBOARD_FILENAME}")
        }
        render contentType: "text/html", data: bytes
    } catch (Exception e) {
        log.error "Error viewing dashboard ${DASHBOARD_FILENAME}: ${e.message}"
        return renderResponse(500, "Error viewing dashboard: ${DASHBOARD_FILENAME}")
    }
}

// API endpoint: List files
def listFiles() {
    if (!isLocalRequest()) return renderResponse(403, LOCAL_ONLY_MESSAGE)
    // Accept folder param from either JSON body or query string
    def folder = (request.JSON?.folder) ?: params.folder
    //logDebug("Listing files in folder: ${folder ?: 'all'}"

    def files
    if (folder) {
        files = getFilesInFolder(folder)
    } else {
        // Get all files and folders
        def allFiles = getFilteredFiles()
        def folders = getFolders()
        files = []
        // Add folders first
        folders.each { folderInfo ->
            files << [
                name        : folderInfo.name,
                fullName    : folderInfo.fullName,
                size        : folderInfo.size,
                lastModified: folderInfo.lastModified,
                isFolder    : true
            ]
        }
        // Add only files that are not in any folder and not marker files
        def folderNames = folders.collect { it.name }
        allFiles.each { file ->
            if (!isMarker(file.name) && folderOf(file.name, folderNames) == null) {
                files << [
                    name        : file.name,
                    fullName    : file.name,
                    size        : file.size,
                    lastModified: file.date,
                    isFolder    : false
                ]
            }
        }
    }

    def response = [
        files: files,
        total: files.size()
    ]

    render contentType: "application/json", data: JsonOutput.toJson(response)
}

// API endpoint: List folders
def listFolders() {
    if (!isLocalRequest()) return renderResponse(403, LOCAL_ONLY_MESSAGE)
    def folders = getFolders()
    def response = [
        folders: folders,
        total  : folders.size()
    ]

    render contentType: "application/json", data: JsonOutput.toJson(response)
}

// API endpoint: Upload file
def uploadFile() {
    if (!isLocalRequest()) return renderResponse(403, LOCAL_ONLY_MESSAGE)
    def params = request.JSON ?: [:]
    def filename = params.filename
    def content = params.content
    def folder = params.folder

    logDebug("Uploading file: ${filename} to folder: ${folder ?: 'root'}")

    if (!filename || !content) {
        log.error "Missing filename: ${filename} or content"
        return renderResponse(400, "Missing filename or content")
    }
    if (!isValidName(filename.replaceAll(' ', getSpaceChar()))) {
        return renderResponse(400, "Invalid file name: ${filename} (allowed: ${NAME_RULE})")
    }
    String safeFolder = folder ? folder.replaceAll(' ', getSpaceChar()) : null
    def files
    try {
        files = listHubFiles()
    } catch (Exception e) {
        log.error "Upload ${filename}: could not list files: ${e.message}"
        return renderResponse(500, "Could not list files: ${e.message}")
    }
    def folderNames = folderNamesIn(files)
    if (safeFolder && !folderNames.contains(safeFolder)) {
        return renderResponse(404, "Folder not found: ${folder}")
    }
    String baseName = filename.replaceAll(' ', getSpaceChar())
    String target = nameIn(safeFolder, baseName, folderNames)
    if (!target) {
        return renderResponse(409, notInFolderMessage(safeFolder, baseName, folderNames))
    }
    if (target == DASHBOARD_FILENAME) {
        return renderResponse(400, "Cannot replace dashboard file: ${DASHBOARD_FILENAME}")
    }
    // replace: false (the dashboard sends it when it had to change the name) refuses an existing file
    if (params.replace == false && files.any { it.name == target }) {
        return renderResponse(409, "${target} already exists")
    }

    // Decode base64 content
    byte[] fileContent
    try {
        fileContent = content.decodeBase64()
    } catch (Exception e) {
        log.error "Invalid content encoding: ${e.message}"
        return renderResponse(400, "Invalid content for ${filename}")
    }

    def success = uploadFileWithOrganization(target, fileContent, null)

    if (success) {
        return renderResponse(200, "File uploaded successfully")
    } else {
        return renderResponse(500, "Failed to upload file: ${filename}")
    }
}

// API endpoint: Delete file
def deleteFile() {
    if (!isLocalRequest()) return renderResponse(403, LOCAL_ONLY_MESSAGE)
    def params = request.JSON ?: [:]
    def filename = params.filename

    if (!filename) {
        log.error "Missing filename"
        return renderResponse(400, "Missing filename")
    } else if (filename == DASHBOARD_FILENAME) {
        log.error "Cannot delete dashboard file: ${DASHBOARD_FILENAME}"
        return renderResponse(400, "Cannot delete dashboard file: ${DASHBOARD_FILENAME}")
    }

    logDebug("Deleting file: ${filename}")
    try {
        if (!listHubFiles().any { it.name == filename }) {
            log.error "File not found: ${filename}"
            return renderResponse(404, "file not found: ${filename}")
        }
        safeDeleteHubFile(filename)
        return renderResponse(200, "File deleted successfully")
    } catch (Exception e) {
        log.error "Error deleting file ${filename}: ${e.message}"
        return renderResponse(500, "Failed to delete file: ${filename}: ${e.message}")
    }
}

// API endpoint: Download file
def downloadFile() {
    if (!isLocalRequest()) return renderResponse(403, LOCAL_ONLY_MESSAGE)
    def filename = params.filename
    if (!filename) {
        return renderResponse(400, "Missing filename")
    }

    try {
        byte[] bytes
        try {
            bytes = safeDownloadHubFile(filename)
        } catch (NoSuchFileException e) {
            return renderResponse(404, "File not found: ${filename}")
        }
        if (bytes == null) {
            // No bytes: the listing tells a missing or empty file from one that could not be read
            Long size = sizesOf(listHubFiles())[filename]
            if (size == null) return renderResponse(404, "File not found: ${filename}")
            if (size != 0) return renderResponse(500, "Could not read ${filename}")
            bytes = new byte[0]
        }

        def ext = filename.tokenize('.').last().toLowerCase()
        def contentType = [
            jpg : "image/jpeg",
            jpeg: "image/jpeg",
            png : "image/png",
            gif : "image/gif",
            pdf : "application/pdf",
            txt : "text/plain",
            html: "text/html",
            css : "text/css",
            js  : "application/javascript",
            json: "application/json",
            xml : "application/xml"
        ][ext] ?: "application/octet-stream"

        render contentType: contentType, data: bytes
    } catch (Exception e) {
        log.error "Error downloading file ${filename}: ${e.message}"
        return renderResponse(500, "File not found: ${filename}, error: ${e.message}")
    }
}

// API endpoint: Create folder
def createFolder() {
    if (!isLocalRequest()) return renderResponse(403, LOCAL_ONLY_MESSAGE)
    def params = request.JSON ?: [:]
    def folderName = params.folderName

    if (!folderName) {
        return renderResponse(400, "Missing folder name")
    }
    // Validation: cannot start with period
    if (folderName.startsWith('.')) {
        return renderResponse(400, "Folder names cannot start with a period")
    }
    // Replace spaces with FILE_SAFE_CHAR
    def safeFolderName = folderName.replaceAll(' ', getSpaceChar())
    if (!isValidFolderName(safeFolderName)) {
        return renderResponse(400, "Invalid folder name: ${folderName} (allowed: ${FOLDER_NAME_RULE})")
    }

    def success = createFolder(safeFolderName)

    if (success) {
        return renderResponse(200, "Folder created successfully")
    } else {
        return renderResponse(500, "Failed to create folder: ${folderName}")
    }
}

// API endpoint: Delete folder
def deleteFolder() {
    if (!isLocalRequest()) return renderResponse(403, LOCAL_ONLY_MESSAGE)
    def params = request.JSON ?: [:]
    def folderName = params.folderName

    if (!folderName) {
        return renderResponse(400, "Missing folder name")
    }

    def deletedCount = deleteFolder(folderName)

    if (deletedCount >= 0) {
        return renderResponse(200, "Folder deleted successfully (${deletedCount} files)")
    } else {
        return renderResponse(500, "Failed to delete folder: ${folderName}")
    }
}

// API endpoint: Move file
def moveFile() {
    if (!isLocalRequest()) return renderResponse(403, LOCAL_ONLY_MESSAGE)
    def params = request.JSON ?: [:]
    def filename = params.filename
    def targetFolder = params.targetFolder

    if (!filename) {
        log.error "moveFile: Missing filename"
        return renderResponse(400, "Missing filename")
    } else if (filename == DASHBOARD_FILENAME) {
        log.error "Cannot move dashboard file: ${DASHBOARD_FILENAME}"
        return renderResponse(400, "Cannot move dashboard file: ${DASHBOARD_FILENAME}")
    }

    try {
        def files = listHubFiles()
        def folderNames = folderNamesIn(files)
        String toFolder = targetFolder ? targetFolder.replaceAll(' ', getSpaceChar()) : null
        if (toFolder && !folderNames.contains(toFolder)) {
            return renderResponse(404, "Folder not found: ${targetFolder}")
        }

        // Remove the file's current folder prefix, if any
        String fromFolder = folderOf(filename, folderNames)
        String baseFilename = fromFolder ? filename.substring((FOLDER_PREFIX + fromFolder + "_").length()) : filename
        String newFilename = nameIn(toFolder, baseFilename, folderNames)
        if (!newFilename) {
            return renderResponse(409, notInFolderMessage(toFolder, baseFilename, folderNames))
        }

        logDebug("moveFile: file: ${filename} -> ${newFilename}")

        // If the new filename is the same as the old, just return success
        if (newFilename == filename) {
            return renderResponse(200, "File already in target location")
        }
        if (newFilename == DASHBOARD_FILENAME) {
            return renderResponse(400, "Cannot replace dashboard file: ${DASHBOARD_FILENAME}")
        }

        def failure = copyThenDelete(filename, newFilename, sizesOf(files))
        if (failure) {
            return renderResponse(failure[0], failure[1])
        }
        return renderResponse(200, "File moved successfully")
    } catch (Exception e) {
        log.error "Error moving file ${filename}: ${e.message}"
        return renderResponse(500, "Failed to move file: ${e.message}")
    }
}

// API endpoint: Rename file or folder
def renameFile() {
    if (!isLocalRequest()) return renderResponse(403, LOCAL_ONLY_MESSAGE)
    def params = request.JSON ?: [:]
    def oldName = params.oldName
    def newName = params.newName
    def isFolder = params.isFolder

    if (!oldName || !newName) {
        return renderResponse(400, "Missing oldName or newName")
    } else if (oldName == DASHBOARD_FILENAME) {
        log.error "Cannot rename dashboard file: ${DASHBOARD_FILENAME}"
        return renderResponse(400, "Cannot rename dashboard file: ${DASHBOARD_FILENAME}")
    }

    logDebug("Renaming ${isFolder ? 'folder' : 'file'}: ${oldName} to ${newName}")

    try {
        def allFiles = listHubFiles()
        def folderNames = folderNamesIn(allFiles)
        Map<String, Long> sizes = sizesOf(allFiles)
        if (isFolder) {
            return renameFolder(oldName, newName, allFiles, folderNames, sizes)
        }
        // Rename a file, keeping it in its folder
        String folder = folderOf(oldName, folderNames)
        String prefix = folder ? FOLDER_PREFIX + folder + "_" : ""
        String baseName = (prefix && newName.startsWith(prefix)) ? newName.substring(prefix.length()) : newName
        if (!isValidName(baseName)) {
            return renderResponse(400, "Invalid file name: ${newName} (allowed: ${NAME_RULE})")
        }
        if (!sizes.containsKey(oldName)) {
            return renderResponse(404, "File not found: ${oldName}")
        }
        String target = nameIn(folder, baseName, folderNames)
        if (!target) {
            return renderResponse(409, notInFolderMessage(folder, baseName, folderNames))
        }
        if (target == oldName) {
            return renderResponse(200, "File name unchanged")
        }
        if (target == DASHBOARD_FILENAME) {
            return renderResponse(400, "Cannot replace dashboard file: ${DASHBOARD_FILENAME}")
        }
        def failure = copyThenDelete(oldName, target, sizes)
        if (failure) {
            return renderResponse(failure[0], failure[1])
        }
        return renderResponse(200, "File renamed successfully")
    } catch (Exception e) {
        log.error "Error renaming: ${oldName} to ${newName}: ${e.message}"
        return renderResponse(500, "Failed to rename: ${e.message}")
    }
}

// Renames a folder: new marker first, then each file, old marker last. A file that fails stays in the old folder,
// both folders stay listed and the reply names it. state.folderRename records the pair until it completes, so the
// same rename, or the one back, can run again to finish it; any other existing name is refused.
def renameFolder(String oldName, String newName, allFiles, List<String> folderNames, Map<String, Long> sizes) {
    if (!isValidFolderName(newName)) {
        return renderResponse(400, "Invalid folder name: ${newName} (allowed: ${FOLDER_NAME_RULE})")
    }
    if (!folderNames.contains(oldName)) {
        return renderResponse(404, "Folder not found: ${oldName}")
    }
    def pending = state.folderRename
    boolean resuming = pending && ((pending.from == oldName && pending.to == newName) || (pending.from == newName && pending.to == oldName))
    if (folderNames.contains(newName) && !resuming) {
        return renderResponse(409, "Folder already exists: ${newName}")
    }
    def oldMarker = "${FOLDER_PREFIX}${oldName}${FOLDER_NAME_SUFFIX}"
    def newMarker = "${FOLDER_PREFIX}${newName}${FOLDER_NAME_SUFFIX}"
    state.folderRename = [from: oldName, to: newName]
    if (!folderNames.contains(newName)) {
        byte[] marker = "Folder created: ${new Date()}".getBytes("UTF-8")
        try {
            safeUploadHubFile(newMarker, marker)
        } catch (Exception e) {
            return renderResponse(500, "Could not write ${newMarker}: ${e.message}")
        }
        if (!readsBack(newMarker, marker.length)) {
            return renderResponse(500, "Could not write ${newMarker}")
        }
        folderNames = folderNames + [newName]
    }
    def filesToRename = allFiles.findAll { !isMarker(it.name) && folderOf(it.name, folderNames) == oldName }
    logDebug("Renaming ${filesToRename.size()} files in folder ${oldName}")
    def failures = []
    filesToRename.each { file ->
        String baseName = file.name.substring((FOLDER_PREFIX + oldName + "_").length())
        String target = nameIn(newName, baseName, folderNames)
        def failure
        try {
            failure = target ? copyThenDelete(file.name, target, sizes) : [409, notInFolderMessage(newName, baseName, folderNames)]
        } catch (Exception e) {
            failure = [500, "${file.name}: ${e.message}"]
        }
        if (failure) failures << failure[1]
    }
    if (failures) {
        log.error "Folder rename ${oldName} -> ${newName}: ${failures}"
        return renderResponse(500, "${failures.size()} of ${filesToRename.size()} files stayed in ${oldName}: ${failures[0]}")
    }
    try {
        safeDeleteHubFile(oldMarker)
    } catch (Exception e) {
        return renderResponse(500, "Files moved to ${newName}, but could not delete ${oldMarker}: ${e.message}")
    }
    state.remove('folderRename')
    return renderResponse(200, "Folder and contents renamed successfully")
}

// Hubitat's cloud relay (cloud.hubitat.com) serves every app endpoint with the same access token,
// whatever the app's own links show. File Manager+ is local only, so relayed requests are refused.
// Only an explicit "local" passes: a missing or unknown requestSource is refused too.
boolean isLocalRequest() {
    return request?.requestSource == "local"
}

// return a consistent JSON response:
// [success: true/false, message: "text"]
def renderResponse(status, message) {
    def json = [success: status == 200, message: message]
    render status: status, contentType: "application/json", data: JsonOutput.toJson(json)
}

// Method to get public URLs for files
def getPublicUrl(String filename) {
    def safeName = safeName(filename)
    return "${getFullLocalApiServerUrl()}/download/${safeName}?access_token=${state.accessToken}"
}

// Safe filename utility
static String safeName(String filename) {
    return filename?.replaceAll("[^a-zA-Z0-9_.\\-]", "")
}

byte[] safeDownloadHubFile(String fileName) {
    for (int i = 1; i <= 3; i++) {
        try {
            byte[] result = downloadHubFile(fileName)
            if (result != null && result.length > 0) {
                return result
            }
            log.warn "Empty result downloading ${fileName} (attempt ${i}/3). Retrying ..."
        } catch (AccessDeniedException ex) {
            log.warn "AccessDeniedException: ${fileName}: ${ex.message}. Retrying (${i}/3) ..."
        }
        pauseExecution(500)
    }
    log.error "Failed to download ${fileName} after 3 attempts"
    return null
}

void safeUploadHubFile(String fileName, byte[] bytes) {
    for (int i = 1; i <= 3; i++) {
        try {
            uploadHubFile(fileName, bytes)
            return
        } catch (AccessDeniedException ex) {
            log.warn "AccessDeniedException: ${fileName}: ${ex.message}. Retrying (${i} / 3) ..."
            pauseExecution(500)
        }
    }

    log.error "Failed to upload ${fileName} after 3 attempts"
    throw new IllegalStateException("Failed to upload ${fileName} after 3 attempts")
}

void safeDeleteHubFile(String fileName) {
    for (int i = 1; i <= 3; i++) {
        try {
            deleteHubFile(fileName)
            return
        } catch (AccessDeniedException ex) {
            log.warn "AccessDeniedException: ${fileName}: ${ex.message}. Retrying (${i} / 3) ..."
            pauseExecution(500)
        }
    }

    log.error "Failed to delete ${fileName} after 3 attempts"
    throw new IllegalStateException("Failed to delete ${fileName} after 3 attempts")
}

private logDebug(msg) {
    if (settings?.debugOutput) {
        log.debug("$msg")
    }
}
