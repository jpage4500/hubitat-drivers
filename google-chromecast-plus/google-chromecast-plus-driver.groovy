/**
 * ------------------------------------------------------------------------------------------------------------------------------
 * ** Google Chromecast+ **
 *
 * Native Hubitat driver for Google Cast (Chromecast) devices. Speaks the CASTV2 protocol directly over a
 * TLS raw socket (port 8009) - no external bridge, no protobuf library (the single CastMessage envelope is
 * hand-encoded; all real payloads are JSON).
 *
 * ONE driver, TWO roles (selected at runtime by the "role" data value):
 *   - PARENT (role=parent, created by the app): manages child devices + group actions + aggregate status.
 *   - CHILD  (role=child, one per Chromecast):  owns a socket, full protocol, TTS/media/transport/status.
 *
 * Fixes the built-in integration's headline bugs: the 2-second TTS cutoff (answer heartbeat PINGs
 * synchronously; gate the restore on real MEDIA_STATUS transitions) and first-word clipping (bake the
 * lead-in pause into the TTS clip itself as an SSML <break> - per-device "Lead-in delay" preference - so the
 * announcement is one media item with no hub-hosted pre-roll to swap in).
 *
 * TTS text may contain SSML. Callers that sanitize HTML (Rule Machine) strip everything between < and >, so
 * a brace spelling is accepted too:  Hello {break time="2s"/} World  ==  Hello <break time="2s"/> World.
 * ------------------------------------------------------------------------------------------------------------------------------
 **/

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.Field
import hubitat.helper.HexUtils
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

// -- CASTV2 constants --
@Field static final String NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
@Field static final String NS_HEARTBEAT  = "urn:x-cast:com.google.cast.tp.heartbeat"
@Field static final String NS_RECEIVER   = "urn:x-cast:com.google.cast.receiver"
@Field static final String NS_MEDIA      = "urn:x-cast:com.google.cast.media"
@Field static final String SRC     = "sender-0"
@Field static final String RECV    = "receiver-0"
@Field static final String APP_DMR = "CC1AD845"          // Default Media Receiver
@Field static final Integer CAST_PORT = 8009
// value for an empty now-playing string attribute. Not "": the hub turns an empty-string event into null, which is
// broadcast but never stored as the current value - so the old track stays current and, since currentValue never
// reads back "", sendEventIfChanged re-sends the "clear" on every poll.
@Field static final String NO_MEDIA = "none"

// -- TTS text (see unescapeSsml) --
// {tag ...} spelling of an SSML tag, for callers that strip angle brackets. Only real SSML tag names are
// converted, so ordinary braces (or a Hubitat %variable% that expands to some) are spoken as typed.
// Case-sensitive on purpose: SSML is XML, so <BREAK/> would be rejected by the TTS engine and lose the whole
// announcement - leaving "{BREAK/}" as literal text instead makes the typo audible rather than silent.
@Field static final String SSML_ALIAS_RX = '\\{(/?(?:break|speak|prosody|emphasis|say-as|sub|phoneme|voice|audio|lang|mark|p|s|w)\\b[^{}]*)\\}'
// a void tag written without its closing slash - <break time="2s"> - is invalid SSML and can fail the whole
// announcement, so close it rather than pass it through
@Field static final String SSML_VOID_RX = '<(break|mark)([^<>/]*)>'


// per-device, cross-callback state (parse/socketStatus/scheduled jobs can run on different threads)
@Field static final Map rxBuf   = new ConcurrentHashMap()   // device.id -> hex String (rx accumulator)
@Field static final Map pending = new ConcurrentHashMap()   // "devId:getStatus" -> [type, ts, rid] (coalesce + stale-status watchdog)
@Field static final Map lastRx  = new ConcurrentHashMap()   // device.id -> Long epoch ms of last inbound frame.
// MUST live here, not in state: parse() (socket thread) and heartbeatTick() (scheduled) run concurrently, and a
// state write-back from heartbeatTick clobbers parse()'s update - which froze lastRxTs and tripped the 35s watchdog.
@Field static final Map missedStatus = new ConcurrentHashMap() // device.id -> consecutive unanswered receiver GET_STATUS
@Field static final Map lastRecvConn = new ConcurrentHashMap() // device.id -> Long epoch ms of last CONNECT to receiver-0
// Same reason as lastRx: these are touched by both parse() (reset on RECEIVER_STATUS) and scheduled jobs
// (increment on poll / re-CONNECT on heartbeat), so they can't live in state without racing.
@Field static final Map lastMedia = new ConcurrentHashMap() // device.id -> last logged now-playing summary (debug-log dedup; @Field so a scheduled-job state write can't clobber it)
@Field static final Map reqId   = new ConcurrentHashMap() // device.id -> AtomicInteger request-id counter; atomic because parse() and the scheduled poll allocate ids concurrently (a plain state.requestId++ raced -> duplicate ids)
@Field static final Map priorApp = new ConcurrentHashMap() // device.id -> what was playing right before we launched the DMR over it (see capturePriorApp); written by the command thread, read by parse() -> can't live in state
@Field static final Map imageSess = new ConcurrentHashMap() // device.id -> showImage bookkeeping [url, secs, shown, armed, restoreVol, imageVol, mediaSessionId, sessionId, loadSent, loadReqId, timedOut, pendingRestore, prevUrl]; written from parse() as well as the command thread, so it can't live in state (a scheduled-job write-back could reset "armed" and the periodic status polls would keep pushing the timeout out). See showImage.
@Field static final Integer IMAGE_SEND_CHECK_SEC = 6   // how long after showImage its LOAD should have gone out (a cold launch takes ~2 s)
@Field static final Integer IMAGE_SEND_CHECKS = 5      // checks before giving up on an image whose LOAD never went out
@Field static final Map ttsLoadReq = new ConcurrentHashMap() // device.id -> requestId of the current announcement's LOAD (0 = announcement started, LOAD not sent yet); lets handleMediaError ignore errors for any other LOAD
@Field static final Map ttsSlot = new ConcurrentHashMap() // device.id -> which of the two File Manager TTS files (0/1) was written last (see localTtsUrl)
@Field static final Map connAttempt = new ConcurrentHashMap() // device.id -> AtomicInteger, bumped by every connect() and re-point; a connect() that comes back to a newer number was superseded (see connect)
@Field static final Map connNow = new ConcurrentHashMap() // device.id -> last value setConn stored; a superseded connect() puts it back so its own stale state.conn isn't what gets saved
@Field static final Integer MAX_MISSED_STATUS = 3   // unanswered receiver polls before we treat the socket as a zombie
@Field static final Long RECV_RECONNECT_MS = 120000L // re-assert the receiver-0 virtual connection this often
// A command sent while the device can't be reached (a Cast group mid-move to another speaker, a speaker briefly off
// Wi-Fi) is held this long and runs once the device answers, instead of being dropped (see heldActions)
@Field static final Long HOLD_MS = 60000L
@Field static final List HOLD_TYPES = ["announce", "media", "setVolume", "setMute", "launch"]
// markOffline's reconnect attempts: quick at first (most outages are a Wi-Fi blip or a group move), then every 5 min
@Field static final List OFFLINE_RETRY_S = [30, 60, 120, 300]
@Field static final Integer HELD_RETRY_S = 10       // ...but this often while a command is held, or it would mostly expire first

metadata {
    definition(
        name: "Google Chromecast+",
        namespace: "jpage4500",
        author: "Joe Page",
        importUrl: "https://raw.githubusercontent.com/jpage4500/hubitat-drivers/master/google-chromecast-plus/google-chromecast-plus-driver.groovy"
    ) {
        capability "Initialize"
        capability "Refresh"
        capability "SpeechSynthesis"
        capability "AudioNotification"
        capability "MusicPlayer"
        capability "AudioVolume"

        // child-mode manual controls
        command "reconnect"
        command "disconnect"
        command "launchApp", [[name: "App ID*", type: "STRING", description: "Cast app id, e.g. CC1AD845"]]
        command "stopApp"
        command "showImage", [[name: "Image URL*", type: "STRING", description: "http(s) URL of an image (.jpg/.png/.gif/.webp/.bmp; no extension = sent as JPEG, e.g. a camera snapshot URL)"],
                              [name: "Seconds", type: "NUMBER", description: "How long to show it, then close the cast session (blank or 0 = leave it up; fractions round up)"],
                              [name: "Volume", type: "NUMBER", description: "Volume (0-100) for the cast start sound; the previous volume is restored when the image session ends (blank = leave volume alone)"]]

        // -- now-playing / status (child mode) --
        attribute "connectionStatus", "string"   // sticky reachability: online / offline (idle until first connect; disconnected = manual)
        attribute "currentApp", "string"          // e.g. "Netflix", "Default Media Receiver"
        attribute "appStatusText", "string"        // free-text now-playing hint from the app
        attribute "playbackStatus", "string"       // raw Cast playerState: PLAYING/PAUSED/BUFFERING/IDLE
        attribute "mediaTitle", "string"
        attribute "mediaArtist", "string"
        attribute "mediaAlbum", "string"
        attribute "albumArtUrl", "string"
        attribute "mediaSeries", "string"
        attribute "mediaEpisode", "string"
        attribute "mediaContentId", "string"
        attribute "mediaDuration", "number"
        attribute "mediaPosition", "number"
        attribute "refreshTime", "number"          // polling interval (secs) pushed from the app
        attribute "deviceType", "string"           // audio / video / group, derived from mDNS capabilities

        // -- aggregate (parent mode) --
        attribute "deviceCount", "number"
        attribute "playingCount", "number"
        attribute "summary", "string"
    }

    preferences {
        input name: "keepAlive", type: "bool", title: "Real-time updates", description: "Keeps a persistent connection to the device. Turn OFF to poll on-demand (quieter, higher latency)", defaultValue: true
        input name: "ttsVolume", type: "number", title: "Announcement volume (0-100, blank = leave current)", description: "NOTE: this sets the volumne on every TTS request. For more fine-grained control, leave this blank and call the Play Text with volume argument command instead", required: false, range: "0..100"
        input name: "leadInDelay", type: "decimal", title: "Lead-in delay (seconds, e.g. 0.5; 0 = none)", description: "Prepends a silent pause to TTS announcements to prevent clipping on slow-to-wake devices", defaultValue: 0, range: "0..5"
        input name: "ttsFromFiles", type: "bool", title: "Play announcements from File Manager", description: "Turn ON if short announcements are silent on this device (seen on the 2025 Google Home Speaker). Copies each announcement to the hub's File Manager and plays it from there, which adds a small delay", defaultValue: false
        input name: "stopAfterTts", type: "bool", title: "Stop after TTS is complete", description: "When an announcement ends, close the cast session so the device returns to its default state", defaultValue: false
        // debug logging is a single toggle in the app (broadcast as state.debug); no per-device switch
    }
}

// ============================================================================
// role
// ============================================================================
private String getIp()     { return getDataValue("ip") }
private Integer getPort()  { return (getDataValue("port") ?: "${CAST_PORT}") as Integer }
// null (never saved) counts as ON, so app-created children get real-time until explicitly turned off
private boolean isKeepAlive() { return settings.keepAlive != false }
// lead-in delay (seconds, 0 = none): per-device preference driving an SSML pause prepended to the TTS text.
// Fractional seconds are allowed (0.5 = 500 ms); returned as whole milliseconds, clamped to 0..5000.
private Integer leadInMs() {
    BigDecimal sec = (settings.leadInDelay ?: 0) as BigDecimal
    return Math.max(0, Math.min(5000, (Math.round(sec.doubleValue() * 1000) as Integer)))
}

// Rule Machine (and anything else that sanitizes HTML in a text field) strips everything between < and >,
// so SSML typed into a rule action never reaches the driver - the same text works from the device page.
// Accept two bracket-free spellings and turn them back into real markup:
//   Hello {break time="2s"/} World      (brace alias)
//   Hello &lt;break time="2s"/&gt; World   (HTML entities, also &#60;/&#62;)
// Runs before withLeadIn so its "caller already supplied SSML" check sees the converted tags, and before
// textToSpeech so the engine gets valid SSML. Text with no braces/entities/tags is returned untouched.
private String unescapeSsml(String text) {
    if (!text || !(text.contains('{') || text.contains('&') || text.contains('<'))) return text
    String out = text.replaceAll('&(?:lt|#0*60);', '<').replaceAll('&(?:gt|#0*62);', '>')
    out = out.replaceAll(SSML_ALIAS_RX, '<$1>').replaceAll(SSML_VOID_RX, '<$1$2/>')
    if (out != text) logDebug("SSML: \"${text}\" -> \"${out}\"")
    return out
}

// Prepend an SSML pause so the TTS clip itself opens with silence - a slow-to-wake device (Nest Hub) clips
// into that silence instead of the first words, and it plays as one media item (no separate pre-roll to swap).
// Skipped when the delay is 0 or the caller already supplied SSML. Needs a TTS engine that honors <break>.
private String withLeadIn(String text) {
    Integer ms = leadInMs()
    if (ms <= 0) return text
    String lc = text.toLowerCase()
    if (lc.contains("<break") || lc.contains("<speak")) return text
    return "<break time=\"${ms}ms\"/>${text}"
}

// ============================================================================
// lifecycle
// ============================================================================
def installed() {
    logDebug("installed")
    initialize()
}

def updated() {
    logDebug("updated")
    unschedule()
    if (!settings.ttsFromFiles) deleteTtsFiles()
    // reconnect cleanly if settings/IP changed
    closeSocket()
    initialize()
}

def uninstalled() {
    unschedule()
    closeSocket()
    deleteTtsFiles()
    String key = device.id as String
    rxBuf.remove(key)
    lastRx.remove(key)
    missedStatus.remove(key)
    lastRecvConn.remove(key)
    lastMedia.remove(key)
    reqId.remove(key)
    priorApp.remove(key)
    imageSess.remove(key)
    ttsLoadReq.remove(key)
    ttsSlot.remove(key)
    connAttempt.remove(key)
    connNow.remove(key)
    pending.remove("${device.id}:getStatus")
}

def initialize() {
    nextConnAttempt()                                 // a connect() still blocked on the old address no longer counts
    setConn("IDLE", "initialize")
    state.retryCount = 0
    state.offlineRetry = 0
    state.probing = false
    // Done can re-point an offline device through here: keep the commands markOffline held so they run once it
    // answers (nothing older than HOLD_MS is replayed)
    List held = heldActions()
    state.pendingActions = held
    if (held) logInfo "initialize: ${held.size()} held command(s) will run when ${getIp()}:${getPort()} answers"
    imageQueueDropped()                               // a showImage still queued is gone with the queue
    Map img = imageSess[device.id as String]
    if (img?.shown) {
        img.armed = false                             // updated() unscheduled its timeout: re-arm on the next MEDIA_STATUS
        if (img.timedOut && img.restoreVol != null) runIn(5, "restoreImageVolume")   // ...and the restore fallback
    }
    state.ttsActive = false                           // clear any TTS flags stuck on from a dropped session
    rxBuf[device.id as String] = ""
    sendEventIfChanged("connectionStatus", "idle")
    // markOffline leaves playbackStatus=OFFLINE / status=stopped; a manual Initialize is a full reset, so clear the
    // stale reachability read too - otherwise the device reads connectionStatus=idle but playbackStatus=OFFLINE and
    // looks like Initialize only half-worked. The next receiver status refreshes these to the device's real values.
    sendEventIfChanged("playbackStatus", "IDLE")
    sendEventIfChanged("status", "stopped")
    String dt = getDataValue("deviceType")            // set by the app from mDNS; publish so rules/dashboards see it
    if (dt) sendEventIfChanged("deviceType", dt)
    if ((isKeepAlive() || held) && !isEmpty(getIp())) runIn(2, "connect")
}

// The app is looking for this offline device at another address (relocateOffline; the parent has just set ip/port).
// Unlike initialize() this publishes nothing: the device stays "offline" until an address really answers, so a search
// doesn't fire "went offline" rules once per address. Connects in both modes, so a wrong address is known in seconds.
def tryAddress() {
    nextConnAttempt()
    setConn("IDLE", "trying ${getIp()}:${getPort()}")
    state.retryCount = 0
    state.probing = true
    state.ttsActive = false                           // left over from the session at the old address
    runIn(1, "connect")
}

def refresh() {
    if (isConnectedState()) {
        sendReceiverGetStatus()              // the RECEIVER_STATUS response drives the media-status query (handleReceiverStatus)
    } else if (device.currentValue("connectionStatus") != "offline") {
        // Defer, don't call connect() inline: a TLS connect to an unreachable-but-not-yet-offline device blocks the
        // caller for the full OS TCP connect timeout (~130s - a SYN-dropping host; rawSocket has no connect-timeout
        // option). refresh() runs on the app's single poll thread (pollDevices calls each child serially), so an
        // inline block stalls the whole poll and every device behind it. Hand it to a scheduler thread instead;
        // status still arrives asynchronously via parse(), exactly as before.
        runInMillis(100, "connect")          // (re)connect + GET_STATUS; on-demand devices idle-disconnect after
    }
    // known-offline devices are skipped here; markOffline schedules a slow retry
}

// ============================================================================
// config received from the parent (this driver is child-only)
// ============================================================================

// polling interval relayed from the app via the parent; published for reference (the app drives the poll)
def setRefreshInterval(seconds) {
    state.refreshSec = (seconds ?: 60) as Integer
    sendEvent(name: "refreshTime", value: state.refreshSec)
}

// single debug toggle: the parent broadcasts the flag here; it gates this device's debug logs
def setDebug(flag) { state.debug = (flag as Boolean) }


// ============================================================================
// PUBLIC COMMANDS (per-device Chromecast control)
// ============================================================================

// -- SpeechSynthesis --
def speak(text)                { announce(text, ttsVolume, "restore") }
def speak(text, volume)        { announce(text, volume, "restore") }
def speak(text, volume, voice) { announce(text, volume, "restore", voice) }

// -- AudioNotification / Notification --
def deviceNotification(text)                { speak(text) }
def playText(text)                          { announce(text, ttsVolume, "none") }
def playText(text, volume)                  { announce(text, volume, "none") }
def playTextAndRestore(text, volume = null) { announce(text, volume, "restore") }
def playTextAndResume(text, volume = null)  { announce(text, volume, "resume") }

def playTrack(uri)                          { playMedia(uri, null, null, null, "none") }
def playTrack(uri, volume)                  { playMedia(uri, null, null, volume, "none") }
def playTrackAndRestore(uri, volume = null) { playMedia(uri, null, null, volume, "restore") }
def playTrackAndResume(uri, volume = null)  { playMedia(uri, null, null, volume, "resume") }

// -- MusicPlayer transport --
def play()          { logInfo "play";          sendMediaCommand("PLAY") }
def pause()         { logInfo "pause";         sendMediaCommand("PAUSE") }
def stop()          { logInfo "stop";          sendMediaCommand("STOP") }
def nextTrack()     { logInfo "nextTrack";     sendMediaCommand("QUEUE_NEXT") }
def previousTrack() { logInfo "previousTrack"; sendMediaCommand("QUEUE_PREV") }
def setTrack(uri)     { /* stage a track without playing - not supported by DMR; treat as playTrack */ playTrack(uri) }
def restoreTrack(uri) { playTrack(uri) }
def resumeTrack(uri)  { playTrack(uri) }

// seek (seconds) - custom convenience
def seek(pos) { logInfo "seek: ${pos}"; sendMediaCommand("SEEK", [currentTime: (pos ?: 0) as BigDecimal]) }

// -- AudioVolume / level --
def setVolume(vol) { setDeviceVolume(vol) }
def setLevel(vol)  { setVolume(vol) }
def volumeUp()     { setDeviceVolume(((device.currentValue("volume") ?: 0) as Integer) + 5) }
def volumeDown()   { setDeviceVolume(((device.currentValue("volume") ?: 0) as Integer) - 5) }
def mute()         { setMute(true) }
def unmute()       { setMute(false) }

// -- app control --
def launchApp(appId) { logInfo "launchApp: ${appId}"; enqueue([type: "launch", stage: "receiver", appId: appId]) }
// show a still image on a cast display, then close the session after `seconds` (0/blank = leave it up; fractions
// round up). The countdown starts when the display reports the image is showing (launching the receiver + loading
// takes a few seconds), not when the command runs. A new showImage replaces the picture and restarts the timer. The
// timeout only stops the session if the media session it loaded is still the current one - if something else was
// cast meanwhile, it is left alone. The URL needs no extension (camera snapshot URLs usually have none): anything
// that isn't recognisably another image type is sent as image/jpeg.
//
// volume (optional): set before the receiver launches, so the cast start sound plays at that level. When it differs
// from the current volume, the volume from before the first showImage is restored once the image session ends
// (timeout STOP, the session closing any other way, a failed load, or the queue being dropped). A showImage on top of
// one still showing keeps that original volume as the one to restore. An announcement or track cast over the image
// takes over the restore (see handOverImageVolume).
def showImage(url, seconds = null, volume = null) {
    String u = url as String
    if (isEmpty(u)) return
    BigDecimal sd = ("${seconds ?: ''}".trim() ? (seconds as BigDecimal) : 0)
    Integer secs = (sd > 0 ? (Math.ceil(sd.doubleValue()) as Integer) : 0)
    Integer vol = (volume != null && "${volume}".trim() != "") ? Math.max(0, Math.min(100, (volume as BigDecimal).intValue())) : null
    logInfo "showImage: ${u}${secs > 0 ? " for ${secs}s" : ""}${vol != null ? ", volume ${vol}" : ""}"
    unschedule("imageTimeout")
    unschedule("restoreImageVolume")
    unschedule("imageSendCheck")
    String key = device.id as String
    def cur = device.currentValue("volume")
    boolean volChange = (vol != null && (cur == null || (cur as Integer) != vol))
    // keep the original volume from the first of back-to-back calls; only record one when this call changes it
    // (a no-op restore SET_VOLUME still makes the device beep)
    Integer restoreVol = (Integer) imageSess[key]?.restoreVol
    if (restoreVol == null && volChange && cur != null) restoreVol = cur as Integer
    // the level this image set (kept from an earlier call when this one sets none) - see imageQueueDropped
    Integer imageVol = (vol != null) ? vol : (Integer) imageSess[key]?.imageVol
    // a timed picture this one replaces: its timer is gone, so if this one fails, stopFailedImage closes that one too
    Map prev = imageSess[key]
    String prevUrl = (prev && ((prev.secs ?: 0) > 0 || prev.timedOut)) ? prev.url : null
    if (secs > 0 || restoreVol != null) imageSess[key] = [url: u, secs: secs, shown: false, armed: false, restoreVol: restoreVol, imageVol: imageVol, prevUrl: prevUrl]
    else imageSess.remove(key)
    // receiver-stage action: pump() runs it at READY, before ensureApp launches the media receiver (= the beep)
    if (volChange) setDeviceVolume(vol, true)
    String ctype = inferContentType(u)
    playMedia(u, null, null, null, "none", (ctype.startsWith("image/") ? ctype : "image/jpeg"), true)
    if (imageSess[key]) runIn(IMAGE_SEND_CHECK_SEC, "imageSendCheck", [data: [url: u, check: 1]])
}

// put back the volume showImage replaced. Idempotent: only the first caller (session-end status or the post-STOP
// fallback) does anything.
def restoreImageVolume() {
    Map s = imageSess.remove(device.id as String)
    if (s?.restoreVol == null) return
    logInfo "showImage: restoring volume ${s.restoreVol}"
    setDeviceVolume(s.restoreVol as Integer)
}

// called from handleMediaStatus: the receiver reported our image -> remember the media session it was loaded on (what
// the timeout checks) and start the countdown. Re-arms after initialize() (a preferences save unschedules the job).
// The media session is learned only from the MEDIA_STATUS that answers this image's own LOAD (same requestId): URL
// matching misfires because the doorbell re-sends the same URL, and on a quick double press both LOADs go out before
// any status comes back, so the outgoing picture's PAUSED would be taken for the new one. Only PLAYING/PAUSED on that
// session count as on screen (a displayed image reports PAUSED; the loading statuses are IDLE/BUFFERING, including
// the one just before a LOAD_FAILED). Called for every MEDIA_STATUS; later ones are unsolicited (requestId 0).
private void noteImageShowing(String playerState, msid, rid) {
    Map s = imageSess[device.id as String]
    if (!s || s.pendingRestore || msid == null) return
    if (!s.shown) {
        if (!s.loadSent) return
        if (rid != null && s.loadReqId != null && (rid as Integer) == (s.loadReqId as Integer)) s.mediaSessionId = msid
        if (s.mediaSessionId == null || msid != s.mediaSessionId) return
        if (!(playerState in ["PLAYING", "PAUSED"])) return
        s.shown = true
        s.sessionId = state.sessionId
    } else if (msid != s.mediaSessionId) {
        return
    }
    if ((s.secs ?: 0) > 0 && !s.armed) {
        s.armed = true
        logDebug "showImage: image is showing, closing in ${s.secs}s"
        // the job carries what it needs: after a hub reboot the @Field map is empty but the scheduled job survives
        runIn(s.secs as Integer, "imageTimeout", [data: [url: s.url, mediaSessionId: s.mediaSessionId, sessionId: s.sessionId, restoreVol: s.restoreVol]])
    }
}

def imageTimeout(Map data = null) {
    String key = device.id as String
    Map s = imageSess[key]
    if (!s && data?.url) {
        // hub rebooted since the countdown started: rebuild the entry from the job's data
        s = [url: data.url, secs: 0, shown: true, armed: true, restoreVol: data.restoreVol,
             mediaSessionId: data.mediaSessionId, sessionId: data.sessionId]
        imageSess[key] = s
    }
    if (!s?.shown) return
    s.secs = 0      // countdown done; the entry stays only to drive the volume restore at session end
    s.timedOut = true
    logDebug "imageTimeout: ${s.url}"
    enqueue([type: "stopImage", stage: "receiver", url: s.url, mediaSessionId: s.mediaSessionId, sessionId: s.sessionId])
    if (s.restoreVol != null) runIn(5, "restoreImageVolume")   // fallback in case no session-end RECEIVER_STATUS arrives
    else imageSess.remove(key)
}

// the image session is over (receiver idle, or another app took the display): put the volume back
private void imageSessionEnded() {
    String key = device.id as String
    Map s = imageSess[key]
    if (!s?.shown || s.pendingRestore) return
    unschedule("imageTimeout")
    if (s.restoreVol != null) runIn(1, "restoreImageVolume")   // short delay so it lands after the session teardown
    else imageSess.remove(key)
}

// A timed picture that never showed: close the cast session too. Otherwise the display sits on the blank cast screen
// until the receiver exits (~5 min), and a camera that answers late puts up a picture with no timer. Only while it is
// still the session the picture was loaded on (never-sent pictures have none) and nothing else is on screen in it.
private void stopFailedImage(Map s) {
    if (!((s?.secs ?: 0) > 0) || state.appId != APP_DMR || !state.sessionId) return
    if (s.sessionId && s.sessionId != state.sessionId) return
    String cur = device.currentValue("mediaContentId") as String
    boolean active = device.currentValue("playbackStatus") in ["PLAYING", "PAUSED", "BUFFERING"]
    if (active && !isEmpty(cur) && cur != NO_MEDIA && cur != s.url && cur != s.prevUrl) return
    sendReceiverStop(state.sessionId)
}

// the image's LOAD failed: nothing will ever show, so restore the volume now. Only a LOAD_FAILED answering this image's
// own LOAD counts: LOAD_CANCELLED / INVALID_REQUEST, or an error for an earlier LOAD, arrive when a second showImage
// replaces a first one still loading (a quick double doorbell press), and must not cancel the new image's countdown.
private void imageLoadFailed(Map p) {
    Map s = imageSess[device.id as String]
    if (!s || s.shown || s.pendingRestore) return
    if (p?.type != "LOAD_FAILED" || s.loadReqId == null || (p.requestId as Integer) != (s.loadReqId as Integer)) return
    logWarn "showImage: ${s.url} failed to load"
    unschedule("imageTimeout")
    stopFailedImage(s)
    restoreImageVolume()
}

// the image's LOAD got no answer at all (seen on a Nest Hub with an unreachable host): treat it like a failed load.
// Keyed on the LOAD's requestId so it never touches a newer showImage.
def imageLoadWatchdog(Map data = null) {
    Map s = imageSess[device.id as String]
    if (!s || s.shown || s.pendingRestore || data?.reqId == null || (s.loadReqId as Integer) != (data.reqId as Integer)) return
    logWarn "showImage: ${s.url} still not showing 20s after loading - giving up"
    unschedule("imageTimeout")
    stopFailedImage(s)
    restoreImageVolume()
}

// the image's LOAD never went out. pendingActions and conn live in state, so a parse() that overlaps showImage (the
// SET_VOLUME reply arrives while the command is still running) can write back its older copy and lose the queued LOAD:
// the DMR launches, nothing is loaded, and it sits on its idle screen until it exits ~5 min later. Once loadSent is set
// this does nothing, so a normal image never gets past the first line. Re-queues a lost LOAD once.
def imageSendCheck(Map data = null) {
    Map s = imageSess[device.id as String]
    if (!s || s.shown || s.loadSent || s.pendingRestore || s.url != data?.url) return
    Integer check = (data?.check ?: 1) as Integer
    boolean queued = (state.pendingActions ?: []).any { it.type == "media" && it.image && it.url == s.url }
    String conn = state.conn ?: "IDLE"
    if (queued) {
        // still connecting: the existing queue handling owns it (a drop goes through imageQueueDropped)
        if (conn in ["IDLE", "CONNECTING", "TP_CONNECTING"]) {
            if (check < IMAGE_SEND_CHECKS) runIn(IMAGE_SEND_CHECK_SEC, "imageSendCheck", [data: [url: s.url, check: check + 1]])
            return
        }
        if (check >= IMAGE_SEND_CHECKS) {
            logWarn "showImage: ${s.url} was never sent to the display - giving up"
            state.pendingActions = (state.pendingActions ?: []).findAll { !(it.type == "media" && it.image && it.url == s.url) }
            unschedule("imageTimeout")
            stopFailedImage(s)
            restoreImageVolume()
            return
        }
        if (conn in ["READY", "APP_CONNECTED"]) pump()
    } else {
        if (s.loadRetried) {
            logWarn "showImage: ${s.url} was never sent to the display - giving up"
            unschedule("imageTimeout")
            stopFailedImage(s)
            restoreImageVolume()
            return
        }
        s.loadRetried = true
        logWarn "showImage: ${s.url} was not sent to the display - retrying"
        String ctype = inferContentType(s.url as String)
        playMedia(s.url as String, null, null, null, "none", (ctype.startsWith("image/") ? ctype : "image/jpeg"), true)
    }
    runIn(IMAGE_SEND_CHECK_SEC, "imageSendCheck", [data: [url: s.url, check: check + 1]])
}

// queued actions were dropped (offline / disconnect / initialize). If the image hadn't shown yet we can't tell whether
// its SET_VOLUME went out, so on the next receiver status put the original volume back only if the device still reports
// the image's own level - a setVolume (or a change on the device) made in between is left alone.
private void imageQueueDropped() {
    String key = device.id as String
    Map s = imageSess[key]
    if (!s || s.shown) return
    unschedule("imageTimeout")
    unschedule("restoreImageVolume")
    if (s.restoreVol != null && s.imageVol != null) imageSess[key] = [pendingRestore: true, restoreVol: s.restoreVol, imageVol: s.imageVol]
    else imageSess.remove(key)
}

// an announcement or track is replacing the image: the image's timer and volume restore must not run in the middle of
// it. Returns the image's original volume (or null) for the caller to restore at the right time; the entry is dropped.
private Integer handOverImageVolume() {
    Map s = imageSess.remove(device.id as String)
    if (!s) return null
    unschedule("imageTimeout")
    unschedule("restoreImageVolume")
    return (Integer) s.restoreVol
}

def stopApp()        { logInfo "stopApp"; if (state.sessionId) sendReceiverStop(state.sessionId) }
def reconnect()      { logInfo "reconnect"; closeSocket(); runIn(1, "connect") }
def disconnect()     { logInfo "disconnect"; state.pendingActions = []; imageQueueDropped(); closeSocket(); sendEventIfChanged("connectionStatus", "disconnected") }

// ============================================================================
// CHILD mode: high-level actions
// ============================================================================

private void announce(String text, volume, String mode, String voice = null) {
    if (isEmpty(text)) return
    logInfo "TTS: \"${text}\" (mode=${mode}${volume != null ? ", volume=${volume}" : ""}${voice ? ", voice=${voice}" : ""})"
    String ttsText = withLeadIn(unescapeSsml(text))
    Map tts = voice ? textToSpeech(ttsText, voice) : textToSpeech(ttsText)
    if (!tts?.uri) { logError "announce: textToSpeech returned no uri for '${text}'"; return }
    String url = settings.ttsFromFiles ? localTtsUrl(tts.uri as String) : tts.uri
    enqueue([type: "announce", stage: "app", url: url, dur: (tts.duration ?: 0),
             volume: (volume != null ? volume : ttsVolume), mode: mode, title: "Announcement"])
}

// "Play announcements from File Manager" (opt-in, per device): copy the TTS clip into File Manager and return its
// /local/ URL. The hub reportedly answers a plain GET for /tts/ with 206 Partial Content, and the 2025 Google Home
// Speaker drops short clips (about 1.2s and under) served that way; the same bytes from /local/ (200 OK) play fine.
// Two files per device, used in turn, so a back-to-back announcement doesn't overwrite the clip the speaker may still
// be fetching. ?v= makes every URL unique, so a reused file name can't replay a cached clip.
// Any failure falls back to the original URL - an announcement is never lost to the copy step.
private String localTtsUrl(String ttsUrl) {
    int idx = ttsUrl.indexOf("/tts/")
    if (idx < 0) { logDebug("localTtsUrl: not a hub /tts/ url, playing as is: ${ttsUrl}"); return ttsUrl }
    try {
        byte[] bytes = null
        httpGet([uri: ttsUrl, contentType: "application/octet-stream", timeout: 5]) { resp -> bytes = readResponseBytes(resp.data) }
        if (!bytes) { logWarn "localTtsUrl: ${ttsUrl} returned no audio - playing it directly"; return ttsUrl }
        String key = device.id as String
        Integer slot = (ttsSlot[key] == 0) ? 1 : 0
        String fileName = ttsFileName(slot)
        state.ttsFiles = true               // set before the write, so cleanup covers a write that half-succeeded
        if (!uploadTtsFile(fileName, bytes)) return ttsUrl
        ttsSlot[key] = slot
        String url = "${ttsUrl.substring(0, idx)}/local/${fileName}?v=${now()}"
        logDebug("localTtsUrl: ${bytes.length} bytes -> ${url}")
        return url
    } catch (Exception ex) {
        logWarn "localTtsUrl: couldn't copy ${ttsUrl} to File Manager (${ex.message}) - playing it directly"
        return ttsUrl
    }
}

// binary response body -> byte[]. Normally a stream; a String (if the hub decoded it as text) must go back through
// ISO-8859-1 or the audio is corrupted. The sandbox blocks InputStream/getClass checks, hence the duck typing.
private byte[] readResponseBytes(data) {
    if (data == null) return null
    if (data instanceof String) return data.getBytes("ISO-8859-1")
    ByteArrayOutputStream bos = new ByteArrayOutputStream()
    byte[] buf = new byte[8192]
    int n = data.read(buf)
    while (n != -1) {
        bos.write(buf, 0, n)
        n = data.read(buf)
    }
    return bos.toByteArray()
}

private String ttsFileName(Integer slot) { return "chromecast-tts-${device.id}-${slot}.mp3" }

// uploadHubFile can throw a transient AccessDeniedException, so retry briefly
private boolean uploadTtsFile(String fileName, byte[] bytes) {
    String error = null
    for (int i = 1; i <= 3; i++) {
        try {
            uploadHubFile(fileName, bytes)
            return true
        } catch (Exception ex) {
            error = ex.message
            if (i < 3) pauseExecution(250)
        }
    }
    logWarn "uploadTtsFile: couldn't write ${fileName} (${error}) - playing the announcement directly"
    return false
}

// remove this device's File Manager clips (setting turned off, or device removed)
private void deleteTtsFiles() {
    if (!state.ttsFiles) return
    [0, 1].each { slot ->
        try { deleteHubFile(ttsFileName(slot)) }
        catch (Exception ex) { logDebug("deleteTtsFiles: ${ttsFileName(slot)}: ${ex.message}") }
    }
    state.remove("ttsFiles")
}

// contentType: null = infer from the URL extension; image = this LOAD is a showImage (no image hand-over in startMedia)
private void playMedia(String url, String title, String subtitle, volume, String mode, String contentType = null, boolean image = false) {
    if (isEmpty(url)) return
    logInfo "playMedia: ${url} (mode=${mode ?: "none"}${volume != null ? ", volume=${volume}" : ""})"
    enqueue([type: "media", stage: "app", url: url, title: title, subtitle: subtitle,
             volume: volume, mode: mode ?: "none", contentType: contentType, image: image])
}

// image = this is a showImage's own volume: dropped along with the picture if the device is unreachable (heldActions)
private void setDeviceVolume(vol, boolean image = false) {
    Integer v = Math.max(0, Math.min(100, (vol ?: 0) as Integer))
    logInfo "setVolume: ${v}"
    enqueue([type: "setVolume", stage: "receiver", level: (v / 100.0d), image: image])
    // reflect optimistically; confirmed by RECEIVER_STATUS
    sendEventIfChanged("volume", v)
}

private void setMute(boolean muted) {
    logInfo "${muted ? "mute" : "unmute"}"
    enqueue([type: "setMute", stage: "receiver", muted: muted])
    sendEventIfChanged("mute", muted ? "muted" : "unmuted")
}

// ============================================================================
// action queue + connection pump
// ============================================================================
private void enqueue(Map action) {
    if (action.at == null) action.at = now()           // heldActions() keeps only recent commands
    state.pendingActions = (state.pendingActions ?: []) + [action]
    pump()
}

// advance the connection toward the state the queued actions need, running them when ready
private void pump() {
    def acts = state.pendingActions ?: []
    switch (state.conn ?: "IDLE") {
        case "IDLE":
            // defer connect (see refresh): a blocked TLS connect must not hang the command thread that enqueued this
            // (playText/speak/setVolume ran for ~130s on unreachable devices). The action waits here in pendingActions
            // and drains when the socket lands - pump() re-runs on the connection transition; markOffline drops the
            // queue if the device is unreachable. connect()'s own CONNECTING guard de-dupes overlapping schedules.
            if (acts) runInMillis(100, "connect")
            break
        case "READY":
            def remaining = []
            acts.each { a -> if (a.stage == "receiver") runAction(a) else remaining << a }
            state.pendingActions = remaining
            if (remaining.any { it.stage == "app" }) ensureApp()
            break
        case "APP_CONNECTED":
            // stale APP_CONNECTED: the DMR exited, or some other app now owns the device - including the third-party
            // app finishTts relaunches after an announcement. Loading media into that app's transport would fail, so
            // drop back to READY and relaunch the DMR before running the actions.
            if (!state.transportId || state.appId != APP_DMR) {
                setConn("READY", "stale APP_CONNECTED (app=${state.appId ?: 'none'})")
                pump()
                return
            }
            acts.each { runAction(it) }
            state.pendingActions = []
            break
        // CONNECTING / TP_CONNECTING / APP_LAUNCHING / CLOSING -> wait; pump() re-runs on transition
    }
}

private void runAction(Map a) {
    switch (a.type) {
        case "getStatus":
            sendReceiverGetStatus()          // media status follows from the RECEIVER_STATUS response
            break
        case "setVolume": sendSetVolume([level: a.level]); break
        case "setMute":   sendSetVolume([muted: a.muted]); break
        case "launch":    sendLaunch(a.appId); break
        case "setVolumePre": sendSetVolume([level: a.level]); break
        case "announce":  startAnnounce(a); break
        case "media":     startMedia(a); break
        case "stopImage":
            // match on the receiver + media session the image was loaded on, not the mediaContentId attribute (that is
            // blanked on any IDLE status, which some receivers report for a still image). Any later LOAD gets a new
            // mediaSessionId. After an on-demand reconnect the mediaSessionId isn't known yet -> fall back to the URL.
            String cur = device.currentValue("mediaContentId") as String
            boolean sameSession = (state.appId == APP_DMR && state.sessionId && state.sessionId == a.sessionId)
            boolean sameMedia = (state.mediaSessionId != null) ? (state.mediaSessionId == a.mediaSessionId) : (cur == a.url || isEmpty(cur) || cur == NO_MEDIA)
            if (sameSession && sameMedia) sendReceiverStop(state.sessionId)
            else logDebug "imageTimeout: not stopping - the image is no longer showing (now ${cur ?: 'nothing'}, app=${state.appId ?: 'none'})"
            break
    }
}

// ============================================================================
// TTS-with-restore + media LOAD
// ============================================================================
private void startAnnounce(Map a) {
    Map prior = takePriorApp()          // always consume it: it describes the app THIS action evicted, nothing later
    if (a.mode in ["restore", "resume"]) snapshotForRestore(prior)
    logDebug "TTS: begin (conn=${state.conn}, transport=${state.transportId ? 'set' : 'none'}, mode=${a.mode})"
    ttsLoadReq[device.id as String] = 0     // before ttsActive: an error arriving from here on isn't ours until our LOAD is out
    state.ttsActive = true
    state.ttsStarted = false
    state.ttsMode = a.mode
    state.ttsPhase = "init"
    state.ttsUrl = a.url
    state.ttsTitle = a.title ?: "Announcement"
    state.ttsDur = (a.dur ?: 0)
    state.ttsVolumeApplied = false
    // announcing over a showImage that changed the volume: the announcement takes over that restore, so only one
    // restore runs (the image's own would fire mid-speech and the announcement would then "restore" the image level)
    Integer imgVol = handOverImageVolume()
    if (imgVol != null) {
        if (a.mode in ["restore", "resume"]) state.ttsRestore = ((state.ttsRestore ?: [:]) as Map) + [volume: imgVol]
        if (a.volume == null) {
            // no volume of its own: speak at the level from before the image, not at the image's
            sendSetVolume([level: imgVol / 100.0d])
            sendEventIfChanged("volume", imgVol)
        }
    }
    if (a.volume != null) {
        sendSetVolume([level: (Math.max(0, Math.min(100, (a.volume as Integer))) / 100.0d)])
        state.ttsVolumeApplied = true   // only then does finishTts have a real level to restore - see finishTts
    }
    // any lead-in silence is baked into the TTS clip itself (see withLeadIn); load it as a single media item -
    // no separate pre-roll clip to swap out mid-playback (that swap is what clipped displays like the Nest Hub).
    loadTtsNow()
}

// load the announcement audio and arm the start + end-of-speech watchdogs.
def loadTtsNow() {
    if (!state.ttsActive) return
    state.ttsPhase = "tts"
    state.ttsStarted = false
    Integer reqId = nextRequestId()
    ttsLoadReq[device.id as String] = reqId     // set before the send, so a quick error can be matched to it
    sendMediaLoad(state.ttsUrl, state.ttsTitle ?: "Announcement", null, null, 0, null, reqId)
    runIn(5, "ttsStartCheck")   // warn if the speaker never reports this audio PLAYING (stale/dropped session)
    if ((state.ttsDur ?: 0) > 0) runIn((Math.ceil((state.ttsDur as BigDecimal).doubleValue()) as Integer) + 3, "ttsTimeoutRestore")
}

// diagnostic watchdog: the announcement audio was sent but the speaker never reported it PLAYING. That almost
// always means the media session went stale (the receiver silently dropped our sender while the socket still
// looked alive) - i.e. the "won't announce until you hit Initialize" case. Surface it instead of failing silently.
def ttsStartCheck() {
    if (state.ttsActive && state.ttsPhase == "tts" && !state.ttsStarted) {
        logWarn "TTS: audio sent but speaker never started (conn=${state.conn}, transport=${state.transportId ? 'set' : 'none'}) - session likely stale; hit Initialize or turn off Real-time updates for this device"
    }
}


// A showImage loading over an announcement that changed the volume ends that announcement, and with it the
// announcement's own restore. The image takes it over: when it ends, the volume goes back to the level from before the
// announcement, not to the announcement's.
private void takeOverAnnounceVolume(String url) {
    if (!state.ttsActive || !state.ttsVolumeApplied || !(state.ttsMode in ["restore", "resume"]) || state.ttsRestore?.volume == null) return
    Integer orig = state.ttsRestore.volume as Integer
    String key = device.id as String
    Map img = imageSess[key]
    // an untimed image with no volume has no entry yet; it needs one now to drive the restore
    if (!img || img.url != url) img = [url: url, secs: 0, shown: false, armed: false]
    if (img.imageVol == null) img.imageVol = device.currentValue("volume") as Integer
    img.restoreVol = (img.imageVol == orig) ? null : orig     // already there: a no-op SET_VOLUME would beep
    imageSess[key] = img
}

private void startMedia(Map a) {
    takePriorApp()      // this load owns the device now; don't let the evicted app leak into a later announcement's restore
    if (a.image) takeOverAnnounceVolume(a.url as String)     // needs the TTS fields cleared just below
    state.ttsActive = false
    state.ttsMode = "none"
    Integer reqId = null
    if (a.image) {
        Map img = imageSess[device.id as String]
        if (img && img.url == a.url && !img.shown) {
            img.loadSent = true
            // allocate the LOAD's requestId up front so a LOAD_FAILED can be matched to this image (see imageLoadFailed)
            reqId = nextRequestId()
            img.loadReqId = reqId
            img.sessionId = state.sessionId     // the session stopFailedImage may close; noteImageShowing sets it again
            // some receivers never answer a LOAD whose host is unreachable (no LOAD_FAILED): give up after 20 s
            runIn(20, "imageLoadWatchdog", [data: [reqId: reqId]])
        }
    } else {
        // a track cast over a showImage ends the image: put back the volume it replaced, unless this track sets its own
        Integer imgVol = handOverImageVolume()
        if (imgVol != null && a.volume == null) { sendSetVolume([level: imgVol / 100.0d]); sendEventIfChanged("volume", imgVol) }
    }
    if (a.volume != null) sendSetVolume([level: (Math.max(0, Math.min(100, (a.volume as Integer))) / 100.0d)])
    sendMediaLoad(a.url, a.title, a.subtitle, null, 0, a.contentType as String, reqId)
}

// What was on the device before the announcement, so finishTts can put it back.
//
// `prior` is the pre-launch capture from ensureApp and wins whenever it exists: launching the Default Media Receiver
// EVICTS the app that was playing and rewrites state.appId/transportId, so by the time an announcement starts the live
// state describes our own just-launched DMR - exactly wrong for the case that matters. That misread made finishTts
// treat a third-party app's private handle ("spotify:track:...") as our own cast URL and LOAD it back into the DMR
// (-> LOAD_FAILED, nothing resumed), instead of taking the third-party path below.
private void snapshotForRestore(Map prior) {
    // an announcement fired on top of one still playing: never re-snapshot. What's "playing" now is the previous
    // announcement, so a fresh snapshot would make finishTts replay that clip. Any snapshot the first announcement
    // took still holds the real pre-TTS content; if it took none (mode "none"), restoring nothing is the right answer.
    if (state.ttsActive) return
    boolean evicted = prior && !prior.isEmpty()
    state.ttsRestore = [
        volume    : device.currentValue("volume"),
        appId     : evicted ? prior.appId     : state.appId,
        contentId : evicted ? prior.contentId : device.currentValue("mediaContentId"),
        position  : evicted ? prior.position  : device.currentValue("mediaPosition"),
        wasPlaying: evicted ? prior.wasPlaying : (device.currentValue("playbackStatus") == "PLAYING")
    ]
}

// record the app we're about to push off the device (called just before the DMR launch, while the status still
// describes that app), and hand it to the action that caused the launch
private void capturePriorApp() {
    priorApp[device.id as String] = [
        appId     : state.appId,
        contentId : device.currentValue("mediaContentId"),
        position  : device.currentValue("mediaPosition"),
        wasPlaying: (device.currentValue("playbackStatus") == "PLAYING")
    ]
}

private Map takePriorApp() { return (Map) (priorApp.remove(device.id as String) ?: [:]) }

def ttsTimeoutRestore() { finishTts() }

private void finishTts() {
    if (!state.ttsActive) return
    state.ttsActive = false
    state.ttsPhase = "none"
    unschedule("ttsTimeoutRestore")
    unschedule("ttsStartCheck")
    maybeIdleDisconnect()
    String mode = state.ttsMode ?: "none"
    Map snap = state.ttsRestore ?: [:]
    state.ttsMode = "none"
    state.ttsRestore = [:]

    boolean restored = false
    if (mode != "none") {
        // Restore the pre-announcement volume only if this announcement actually changed it. A no-op SET_VOLUME
        // still makes Google/Nest devices emit their volume-change confirmation beep, so an announcement that never
        // set a volume must send nothing here. Mute is never touched during an announcement, so it needs no restore
        // either - both of these were the source of the end-of-speech chirps users reported.
        if (state.ttsVolumeApplied && snap.volume != null) sendSetVolume([level: ((snap.volume as Integer) / 100.0d)])

        if (snap.appId == APP_DMR && isPlayableUrl(snap.contentId as String) && snap.wasPlaying) {
            // we cast this content ourselves -> we can truly resume it. "resume" picks up where it left off; the
            // position rides along in the LOAD rather than a follow-up SEEK, which had to guess a mediaSessionId -
            // it used the announcement's, which the receiver had already torn down (-> INVALID_MEDIA_SESSION_ID).
            sendMediaLoad(snap.contentId as String, null, null, null, (mode == "resume" ? ((snap.position ?: 0) as Integer) : 0))
            restored = true
        } else if (snap.appId && snap.appId != APP_DMR) {
            // third-party app (Spotify/YouTube/etc.): launching the DMR for the announcement ended its session, and a
            // sender can't restart someone else's content - its contentId is an app-private handle ("spotify:track:..."),
            // not a URL the DMR can play. Best effort: put the app back so the phone/Spotify Connect can re-attach.
            logInfo "finishTts: '${snap.appId}' was playing before the announcement - a third-party Cast app can't be resumed by a sender; relaunching it (playback won't restart on its own)"
            sendLaunch(snap.appId)
            restored = true
        }
    }

    // "Stop after TTS is complete" (opt-in, per device): when the announcement didn't resume/relaunch anything
    // (the device was idle before it), tear down the Default Media Receiver so the device drops back to its
    // ambient state - e.g. a Nest Hub returns to its photo frame instead of the blank cast screen. Skipped when
    // we just restored content (stopping would cut it off). Trade-off: the next announcement relaunches the DMR
    // cold, which can bring back the session-start chime and first-word clipping - hence default off.
    if (settings.stopAfterTts && !restored && state.sessionId) sendReceiverStop(state.sessionId)
}

// only an http(s) URL can be handed back to the Default Media Receiver. A third-party receiver reports an app-private
// contentId ("spotify:track:2noG...", a YouTube video id, ...) which the DMR answers with LOAD_FAILED.
private boolean isPlayableUrl(String s) {
    String u = (s ?: "").toLowerCase()
    return u.startsWith("http://") || u.startsWith("https://")
}

private void sendMediaLoad(String url, String title, String subtitle, String art, Integer startTime = 0, String contentType = null, Integer requestId = null) {
    if (!state.transportId) { logWarn "sendMediaLoad: no transportId"; return }
    String ctype = contentType ?: inferContentType(url)
    Map media = [
        contentId  : url,
        streamType : "BUFFERED",
        contentType: ctype,
        // metadataType 4 = PhotoMediaMetadata, 0 = GenericMediaMetadata
        metadata   : [metadataType: (ctype.startsWith("image/") ? 4 : 0), title: (title ?: ""), subtitle: (subtitle ?: "")]
    ]
    if (art) media.metadata.images = [[url: art]]
    Map load = [type: "LOAD", requestId: (requestId ?: nextRequestId()), autoplay: true, currentTime: (startTime ?: 0), media: media]
    sendCastMessage(SRC, state.transportId, NS_MEDIA, JsonOutput.toJson(load))
}

private void sendMediaCommand(String type, Map extra = [:]) {
    if (!state.transportId || !state.mediaSessionId) {
        logWarn "sendMediaCommand ${type}: no active media session"
        return
    }
    Map m = [type: type, requestId: nextRequestId(), mediaSessionId: state.mediaSessionId] + extra
    sendCastMessage(SRC, state.transportId, NS_MEDIA, JsonOutput.toJson(m))
}

private String inferContentType(String url) {
    String u = (url ?: "").toLowerCase().split("\\?")[0]
    if (u.endsWith(".mp3"))  return "audio/mpeg"
    if (u.endsWith(".m4a") || u.endsWith(".aac")) return "audio/aac"
    if (u.endsWith(".ogg") || u.endsWith(".oga")) return "audio/ogg"
    if (u.endsWith(".flac")) return "audio/flac"
    if (u.endsWith(".wav"))  return "audio/wav"
    if (u.endsWith(".mp4") || u.endsWith(".m4v")) return "video/mp4"
    if (u.endsWith(".m3u8")) return "application/x-mpegurl"
    if (u.endsWith(".mpd"))  return "application/dash+xml"
    // still images (Nest Hub / Chromecast with a screen): the Default Media Receiver displays these when the LOAD
    // says image/*; sent as the audio/mpeg default they fail with LOAD_FAILED
    if (u.endsWith(".jpg") || u.endsWith(".jpeg")) return "image/jpeg"
    if (u.endsWith(".png"))  return "image/png"
    if (u.endsWith(".gif"))  return "image/gif"
    if (u.endsWith(".webp")) return "image/webp"
    if (u.endsWith(".bmp"))  return "image/bmp"
    return "audio/mpeg"
}

// ============================================================================
// connection lifecycle
// ============================================================================
def connect() {
    if (isConnectedState() || state.conn == "CONNECTING") return
    if (isEmpty(getIp())) { logError "connect: no IP configured"; return }
    String key = device.id as String
    rxBuf[key] = ""
    pending.remove("${device.id}:getStatus")   // fresh socket -> clear stale watchdog bookkeeping
    missedStatus[key] = 0
    int attempt = nextConnAttempt()
    setConn("CONNECTING", "connect")
    state.transportId = null; state.sessionId = null; state.mediaSessionId = null
    // deliberately NOT publishing a transient "connecting" here: every poll/reconnect would flip the attribute
    // (online -> connecting -> online) and reset "online since". state.conn (=CONNECTING) tracks it internally;
    // connectionStatus only moves between the sticky outcomes online (receiver status) and offline (unreachable).
    try {
        interfaces.rawSocket.connect(getIp(), getPort(), byteInterface: true, secureSocket: true, ignoreSSLIssues: true)
        lastRx[key] = now()
        sendConnectionConnect(RECV)   // virtual-connect to the platform
        lastRecvConn[key] = now()     // so the periodic re-CONNECT (heartbeatTick) doesn't fire immediately
        startHeartbeat()
        sendReceiverGetStatus()
        setConn("TP_CONNECTING", "socket up, awaiting receiver status")
    } catch (e) {
        String msg = (e.message ?: "").toString()
        // a connect to a dead host can block for ~130s; if the device was re-pointed or reconnected meanwhile, this
        // failure is about the old attempt and must not take the newer connection down
        if (attempt != currentConnAttempt()) {
            logDebug "connect: ignoring the failure of a superseded attempt - ${msg}"
            state.conn = connNow[key] ?: "IDLE"
            return
        }
        setConn("IDLE", "connect failed")
        // an unreachable / powered-off device is expected, not an error -> mark offline, don't tight-loop. A device
        // that is already offline stays offline whatever the error, so the app's search moves on to the next address
        if (msg.toLowerCase() =~ /route|unreachable|timed out|timeout|refused/ || device.currentValue("connectionStatus") == "offline") {
            markOffline(msg)
        } else {
            logWarn "connect: failed to ${getIp()}:${getPort()} - ${msg}"
            if (isKeepAlive()) scheduleReconnect() else { state.pendingActions = []; imageQueueDropped() }
        }
    }
}

// numbers the connection attempts of this device, so connect() can tell whether it was superseded while it blocked
private int nextConnAttempt() {
    String key = device.id as String
    connAttempt.putIfAbsent(key, new AtomicInteger(0))
    return ((AtomicInteger) connAttempt[key]).incrementAndGet()
}
private int currentConnAttempt() { return ((AtomicInteger) connAttempt[device.id as String])?.get() ?: 0 }

private void closeSocket() {
    unschedule("heartbeatTick")
    unschedule("reconnectAttempt")
    try { interfaces.rawSocket.close() } catch (e) { /* ignore */ }
    rxBuf[device.id as String] = ""
    pending.remove("${device.id}:getStatus")
    missedStatus[device.id as String] = 0
    setConn("IDLE", "closeSocket")
    state.transportId = null; state.sessionId = null; state.mediaSessionId = null
}

def socketStatus(String message) {
    try {
        logDebug("socketStatus: ${message}")
        String m = message?.toLowerCase() ?: ""
        if (m.contains("error") || m.contains("closed") || m.contains("failure")) {
            handleSocketDown("socketStatus:${message}")
        }
    } catch (e) {
        // A dying socket makes the platform interrupt the blocked I/O thread; the resulting
        // RuntimeException(InterruptedException) can surface here as an uncaught ERROR even though the
        // teardown/reconnect above already ran. It's benign teardown noise - downgrade to debug so it stops
        // looking like a fault. Anything else is a genuine problem and stays at error.
        if (isInterrupt(e)) logDebug("socketStatus: interrupted during teardown (expected) - ${e.message}")
        else logError("socketStatus: ${e.message}")
    }
}

// true for an InterruptedException or a RuntimeException wrapping one (getClass() is sandbox-blocked, so
// match via instanceof + cause + message). Used to keep expected socket-teardown interrupts out of ERROR.
private boolean isInterrupt(e) {
    if (e instanceof InterruptedException) return true
    if (e?.cause instanceof InterruptedException) return true
    return (e?.message ?: "").toLowerCase().contains("interrupt")
}

private void handleSocketDown(String why) {
    logDebug "socket down (${why})"        // routine, self-healing (scheduleReconnect/next poll) -> debug, not warn
    unschedule("heartbeatTick")
    try { interfaces.rawSocket.close() } catch (e) { /* ignore */ }
    rxBuf[device.id as String] = ""
    setConn("IDLE", "socket down")
    state.transportId = null; state.sessionId = null; state.mediaSessionId = null
    sendEventIfChanged("playbackStatus", "IDLE")
    if (isKeepAlive() || state.ttsActive) {
        scheduleReconnect()
    } else {
        state.pendingActions = []            // on-demand: don't reconnect, the next poll re-establishes
        imageQueueDropped()
    }
}

private void scheduleReconnect() {
    int rc = (state.retryCount ?: 0)
    int delay = Math.min((int) Math.pow(2, Math.min(rc, 6)), 60) + (int) (now() % 3)   // capped + jitter
    state.retryCount = rc + 1
    logDebug("scheduleReconnect: in ${delay}s (retry ${state.retryCount})")
    runIn(delay, "reconnectAttempt")
}

def reconnectAttempt() { if (state.conn == "IDLE") connect() }

// device unreachable (powered off / off network): mark offline quietly and stop looping
private void markOffline(String why) {
    logDebug("offline: ${getIp()} (${why})")
    setConn("IDLE", "offline: ${why}")
    state.transportId = null; state.sessionId = null; state.mediaSessionId = null
    List held = heldActions()
    state.pendingActions = held              // recent commands wait for the device (heldActions); the rest are dropped
    if (held) logInfo "offline at ${getIp()}:${getPort()}; holding ${held.size()} command(s) for up to ${(HOLD_MS / 1000) as Integer} s"
    imageQueueDropped()
    unschedule("heartbeatTick")
    sendEventIfChanged("connectionStatus", "offline")
    sendEventIfChanged("playbackStatus", "OFFLINE")
    sendEventIfChanged("status", "stopped")
    parent?.childStatusChanged()
    // retry quickly at first, then every 5 min (both modes) so recovery is noticed; never a tight loop. While a command
    // is held (HOLD_MS at most) retry every HELD_RETRY_S. Neither those nor the app's probes use up the quick retries.
    int n = (state.offlineRetry ?: 0) as int
    if (!held && !state.probing) state.offlineRetry = n + 1
    state.probing = false
    runIn(held ? HELD_RETRY_S : (OFFLINE_RETRY_S[Math.min(n, OFFLINE_RETRY_S.size() - 1)] as Integer), "connect")
    // tell the app: it looks for the device at another address right away, or moves on if this was one of its tries
    try { parent?.childWentOffline(device.deviceNetworkId) } catch (e) { logDebug "childWentOffline: ${e.message}" }
}

// on reconnect: a command held through an outage that outlasted HOLD_MS is dropped instead of played late
private void dropStaleHeld() {
    List acts = (state.pendingActions ?: []) as List
    Long cutoff = now() - HOLD_MS
    List keep = acts.findAll { a -> !(a.type in HOLD_TYPES) || a.image || ((a.at ?: now()) as Long) >= cutoff }
    if (keep.size() != acts.size()) {
        logInfo "dropped ${acts.size() - keep.size()} command(s) held for more than ${(HOLD_MS / 1000) as Integer} s"
        state.pendingActions = keep
    }
}

// The queued actions worth keeping while the device is unreachable: commands a caller sent (announce, media, volume,
// mute, launch) that are younger than HOLD_MS - a doorbell chime a minute late is still useful, ten minutes late
// isn't. Pictures are left out, with the volume showImage set for them (it has its own timers and volume restore, and a
// picture that turns up long after the event is confusing), and so is internal work such as status polls.
private List heldActions() {
    Long cutoff = now() - HOLD_MS
    return ((state.pendingActions ?: []) as List).findAll { a ->
        (a.type in HOLD_TYPES) && !a.image && ((a.at ?: 0L) as Long) >= cutoff
    }
}

// ============================================================================
// heartbeat (fixes the 2s-cutoff bug)
// ============================================================================
private void startHeartbeat() {
    unschedule("heartbeatTick")
    runIn(5, "heartbeatTick")
}

def heartbeatTick() {
    if (!isConnectedState()) return
    String key = device.id as String
    // dead-connection detection: >2 missed ping cycles
    Long last = lastRx[key] as Long
    if (last && (now() - last) > 35000) {
        logDebug "heartbeat: no data for >35s - reconnecting"   // watchdog self-heals -> debug, not warn
        handleSocketDown("heartbeat-timeout")
        return
    }
    // Re-assert the virtual connection to the platform periodically. The receiver silently drops idle
    // senders from its status-push list (TCP + heartbeat stay up, so the 35s watchdog above never sees it);
    // re-CONNECTing keeps RECEIVER_STATUS - the only way we learn a media app launched - flowing.
    Long lastConn = lastRecvConn[key] as Long
    if (!lastConn || (now() - lastConn) > RECV_RECONNECT_MS) {
        sendConnectionConnect(RECV)
        lastRecvConn[key] = now()
    }
    sendHeartbeatPing()
    runIn(5, "heartbeatTick")
}

// ============================================================================
// protocol send helpers
// ============================================================================
// monotonic, thread-safe request id. parse() (socket thread) and the scheduled poll both allocate ids, so the
// counter must be atomic - a read-modify-write on state.requestId raced and handed two messages the same id.
private int nextRequestId() {
    AtomicInteger a = (AtomicInteger) reqId[device.id as String]
    if (a == null) { reqId.putIfAbsent(device.id as String, new AtomicInteger(0)); a = (AtomicInteger) reqId[device.id as String] }
    return a.incrementAndGet()
}

private void sendConnectionConnect(String dst) { sendCastMessage(SRC, dst, NS_CONNECTION, '{"type":"CONNECT"}') }
private void sendConnectionClose(String dst)   { sendCastMessage(SRC, dst, NS_CONNECTION, '{"type":"CLOSE"}') }
private void sendHeartbeatPing()               { sendCastMessage(SRC, RECV, NS_HEARTBEAT, '{"type":"PING"}') }
private void sendHeartbeatPong(String dst)     { sendCastMessage(SRC, dst ?: RECV, NS_HEARTBEAT, '{"type":"PONG"}') }

private void sendReceiverGetStatus() {
    String pk = "${device.id}:getStatus"
    String key = device.id as String
    if (pending[pk] && (now() - (pending[pk].ts as Long)) < 5000) return   // coalesce rapid duplicate calls
    // Zombie-connection watchdog: a still-outstanding entry here means the *previous* poll's GET_STATUS was
    // never answered (handleReceiverStatus clears it on RECEIVER_STATUS). Heartbeat PONGs keep lastRx fresh so
    // the 35s watchdog can't see this; count consecutive misses and force a full reconnect once we cross the limit.
    if (pending[pk]) {
        int missed = ((missedStatus[key] ?: 0) as Integer) + 1
        missedStatus[key] = missed
        if (missed >= MAX_MISSED_STATUS) {
            logDebug "receiver GET_STATUS unanswered x${missed} - status channel stale, forcing reconnect"   // self-heals -> debug
            missedStatus[key] = 0
            pending.remove(pk)
            handleSocketDown("status-timeout")
            return
        }
    }
    int rid = nextRequestId()
    pending[pk] = [type: "GET_STATUS", ts: now(), rid: rid]
    sendCastMessage(SRC, RECV, NS_RECEIVER, JsonOutput.toJson([type: "GET_STATUS", requestId: rid]))
}

private void sendLaunch(String appId) {
    sendCastMessage(SRC, RECV, NS_RECEIVER, JsonOutput.toJson([type: "LAUNCH", appId: appId, requestId: nextRequestId()]))
}

private void sendReceiverStop(String sessionId) {
    sendCastMessage(SRC, RECV, NS_RECEIVER, JsonOutput.toJson([type: "STOP", sessionId: sessionId, requestId: nextRequestId()]))
}

private void sendSetVolume(Map volMap) {
    // volMap = [level: 0.0-1.0] or [muted: true/false]
    sendCastMessage(SRC, RECV, NS_RECEIVER, JsonOutput.toJson([type: "SET_VOLUME", volume: volMap, requestId: nextRequestId()]))
}

private void sendMediaGetStatus() {
    if (!state.transportId) return
    sendCastMessage(SRC, state.transportId, NS_MEDIA, JsonOutput.toJson([type: "GET_STATUS", requestId: nextRequestId()]))
}

private void sendCastMessage(String srcId, String dstId, String ns, String json) {
    if (isEmpty(dstId)) { logWarn "sendCastMessage: null destination for ns=${ns}"; return }
    try {
        byte[] body = encodeCastMessage(srcId, dstId, ns, json)
        byte[] frame = concatBytes([int32BE((long) body.length), body])
        String hex = HexUtils.byteArrayToHexString(frame)
        if (ns != NS_HEARTBEAT) logTrace("TX ${ns} -> ${dstId}: ${json}")
        interfaces.rawSocket.sendMessage(hex)
    } catch (e) {
        logDebug "sendCastMessage failed (${ns}): ${e.message}"   // write to a dropped socket; handleSocketDown reconnects -> debug
        handleSocketDown("send-exception")
    }
}

private void ensureApp() {
    if (state.appId == APP_DMR && state.transportId) {
        sendConnectionConnect(state.transportId)
        setConn("APP_CONNECTED", "DMR already running, transport reconnected")
        pump()
    } else {
        // the launch evicts whatever app is on the device and rewrites state.appId/transportId - capture the outgoing
        // one first so an announcement's restore/resume can still tell our own cast content from a third-party app
        capturePriorApp()
        sendLaunch(APP_DMR)
        setConn("APP_LAUNCHING", "launching DMR")
    }
}

// ============================================================================
// receive: parse -> reassemble frames -> route
// ============================================================================
def parse(String message) {
    String key = device.id as String
    String buf = (rxBuf[key] ?: "") + (message ?: "").toUpperCase()
    lastRx[key] = now()

    if (buf.length() > 262144) {                 // 128 KB body -> desync; reset
        logWarn "parse: rx overflow (${buf.length()} hex chars) - resetting"
        rxBuf[key] = ""
        return
    }

    while (true) {
        if (buf.length() < 8) break              // need 4 bytes (8 hex) for length prefix
        long bodyLen = readInt32BE(buf.substring(0, 8).decodeHex(), 0)
        if (bodyLen < 0 || bodyLen > 131072) {
            logWarn "parse: bogus frame length ${bodyLen} - resetting"
            rxBuf[key] = ""
            return
        }
        int totalHex = 8 + (int) (bodyLen * 2)
        if (buf.length() < totalHex) break        // whole frame not here yet
        byte[] body = buf.substring(8, totalHex).decodeHex()
        buf = buf.substring(totalHex)
        try { routeIncoming(decodeCastMessage(body)) } catch (e) { logError "route error: ${e.message}" }
    }
    rxBuf[key] = buf
}

private void routeIncoming(Map msg) {
    if (isEmpty(msg?.payload_utf8)) return
    Map p
    try { p = (Map) new JsonSlurper().parseText(msg.payload_utf8) } catch (e) { return }
    switch (msg.namespace) {
        case NS_HEARTBEAT:
            if (p.type == "PING") sendHeartbeatPong(msg.source_id)
            // PONG needs no handling: parse() already refreshed lastRx for any inbound frame, which is what the watchdog checks
            break
        case NS_RECEIVER:
            if (p.type == "RECEIVER_STATUS") handleReceiverStatus(p)
            break
        case NS_MEDIA:
            if (p.type == "MEDIA_STATUS") handleMediaStatus(p)
            else if (p.type in ["LOAD_FAILED", "LOAD_CANCELLED", "INVALID_REQUEST"]) handleMediaError(p)
            break
        case NS_CONNECTION:
            if (p.type == "CLOSE") handlePeerClose(msg.source_id)
            break
    }
}

private void handleReceiverStatus(Map p) {
    pending.remove("${device.id}:getStatus")
    missedStatus[device.id as String] = 0     // a RECEIVER_STATUS response proves the status channel is alive
    def st = p.status ?: [:]
    // volume / mute
    if (st.volume != null) {
        if (st.volume.level != null) sendEventIfChanged("volume", Math.round((st.volume.level as BigDecimal).doubleValue() * 100) as Integer)
        if (st.volume.muted != null) sendEventIfChanged("mute", st.volume.muted ? "muted" : "unmuted")
    }
    // a showImage whose queue was dropped before it showed: put the volume back if the device really is off it
    Map img = imageSess[device.id as String]
    if (img?.pendingRestore && st.volume?.level != null) {
        imageSess.remove(device.id as String)
        Integer curVol = Math.round((st.volume.level as BigDecimal).doubleValue() * 100) as Integer
        if (curVol == (img.imageVol as Integer) && curVol != (img.restoreVol as Integer)) { logInfo "showImage: restoring volume ${img.restoreVol}"; setDeviceVolume(img.restoreVol as Integer) }
    }
    def apps = st.applications ?: []
    if (apps.isEmpty()) {
        sendEventIfChanged("currentApp", "none")
        sendEventIfChanged("appStatusText", NO_MEDIA)
        sendEventIfChanged("playbackStatus", "IDLE")
        sendEventIfChanged("status", "stopped")
        clearNowPlaying()
        state.appId = null; state.transportId = null; state.sessionId = null; state.mediaSessionId = null
        if (state.conn == "APP_CONNECTED") setConn("READY", "DMR exited (receiver idle)")   // a new announce must relaunch it
        // a showImage session has ended -> put its volume back (only once the image has really been on screen: a
        // status taken while the receiver is still launching also reports no apps)
        imageSessionEnded()
    } else {
        // prefer the media-capable app: a receiver can list a control/idle app alongside the one actually playing
        def mediaApp = apps.find { a -> (a.namespaces ?: []).any { it?.name == NS_MEDIA } }
        def app0 = mediaApp ?: apps[0]
        sendEventIfChanged("currentApp", app0.displayName ?: app0.appId)
        sendEventIfChanged("appStatusText", app0.statusText ?: NO_MEDIA)
        state.appId = app0.appId
        // a showImage session has ended and the display went back to its ambient app (e.g. Nest Hub "Backdrop")
        if (app0.appId != APP_DMR) imageSessionEnded()
        String newTransport = app0.transportId
        if (newTransport) {
            boolean changed = (newTransport != state.transportId)
            state.transportId = newTransport
            state.sessionId = app0.sessionId
            if (mediaApp) {
                // virtual-connect once per session (subscribes us to pushed MEDIA_STATUS), then poll now-playing
                // on EVERY receiver status - the old on-transport-change-only gate is what left now-playing
                // frozen (or empty) while music kept playing on an unchanged session.
                if (changed) { state.mediaSessionId = null; sendConnectionConnect(newTransport) }
                sendMediaGetStatus()
            }
        }
    }
    // state transitions
    if (state.conn == "TP_CONNECTING") {
        setConn("READY", "receiver status received")
        state.retryCount = 0
        state.offlineRetry = 0
        state.probing = false
        sendEventIfChanged("connectionStatus", "online")
        // left by markOffline: with an idle/ambient app on the device no MEDIA_STATUS follows to replace it
        if (device.currentValue("playbackStatus") == "OFFLINE") sendEventIfChanged("playbackStatus", "IDLE")
        dropStaleHeld()
        pump()
        maybeIdleDisconnect()
    } else if (state.conn == "APP_LAUNCHING") {
        def ourApp = apps.find { it.appId == APP_DMR }
        if (ourApp?.transportId) {
            state.transportId = ourApp.transportId
            state.sessionId = ourApp.sessionId
            state.appId = ourApp.appId
            sendConnectionConnect(ourApp.transportId)
            setConn("APP_CONNECTED", "DMR launched")
            pump()
        }
    }
    parent?.childStatusChanged()
}

private void handleMediaStatus(Map p) {
    def arr = p.status ?: []
    if (arr.isEmpty()) return
    def s = arr[0]
    if (s.mediaSessionId != null) state.mediaSessionId = s.mediaSessionId
    boolean wasTts = state.ttsActive     // capture before the TTS block below can flip it off (finishTts)

    String ps = s.playerState ?: "UNKNOWN"
    noteImageShowing(ps, s.mediaSessionId, p.requestId)
    sendEventIfChanged("playbackStatus", ps)
    sendEventIfChanged("status", mapPlayerState(ps))
    if (s.currentTime != null) sendEventIfChanged("mediaPosition", (s.currentTime as BigDecimal).intValue())

    String title = null
    String artist = null
    def media = s.media
    if (media != null) {
        if (media.duration != null) sendEventIfChanged("mediaDuration", (media.duration as BigDecimal).intValue())
        if (media.contentId != null) {
            sendEventIfChanged("mediaContentId", media.contentId)
        }
        def md = media.metadata ?: [:]
        title = md.title
        artist = md.artist ?: md.subtitle
        sendEventIfChanged("mediaTitle", title ?: NO_MEDIA)
        sendEventIfChanged("mediaArtist", artist ?: NO_MEDIA)
        sendEventIfChanged("mediaAlbum", md.albumName ?: NO_MEDIA)
        sendEventIfChanged("mediaSeries", md.seriesTitle ?: NO_MEDIA)
        sendEventIfChanged("mediaEpisode", md.episode != null ? "${md.episode}" : NO_MEDIA)
        String art = md.images ? md.images[0]?.url : null
        if (art) sendEventIfChanged("albumArtUrl", art)
        sendEventIfChanged("trackDescription", [title, artist].findAll { it }.join(" - ") ?: NO_MEDIA)
        sendEvent(name: "trackData", value: JsonOutput.toJson([title: title, artist: artist, album: md.albumName, image: art]))
    }

    // TTS restore: the announcement plays as a single media item (any lead-in silence is baked into the clip
    // via withLeadIn). Mark it started on the first real PLAYING, and restore only after it has really gone
    // IDLE - never on a transient INTERRUPTED (that transient is the old 2s-cutoff / first-word bug).
    if (state.ttsActive && state.ttsPhase == "tts") {
        if (ps == "PLAYING") state.ttsStarted = true
        else if (state.ttsStarted && ps == "IDLE" && s.idleReason != "INTERRUPTED") {
            if (s.idleReason == "ERROR") warnTtsError()
            finishTts()
        }
    }

    // Once playback has genuinely stopped, blank the now-playing fields so the device page doesn't keep showing the
    // last track (or a finished announcement) until the receiver happens to report zero apps. That RECEIVER_STATUS
    // path (clearNowPlaying in handleReceiverStatus) is the only other clear, and it lags the actual stop by a
    // poll/reconnect - and never fires at all when an app stays "open" but idle. Skip while a TTS announcement is in
    // flight (it rides through a transient IDLE before restoring prior content, handled just above) and on the
    // INTERRUPTED transient (the old 2s-cutoff artifact).
    if (!wasTts && ps == "IDLE" && s.idleReason != "INTERRUPTED") clearNowPlaying()

    // one concise line whenever the now-playing state changes; skips the frequent position-only MEDIA_STATUS updates
    String summary = [ps, [title, artist].findAll { it }.join(" - ")].findAll { it }.join(" | ")
    if (lastMedia[device.id as String] != summary) {
        lastMedia[device.id as String] = summary
        logDebug("media: ${summary}")
    }

    parent?.childStatusChanged()
    maybeIdleDisconnect()
}

// The speaker reported PLAYING and then gave up with idleReason ERROR: usually nothing was heard. ttsStartCheck can't
// catch this (playback did "start"), so without this warning it looks like a normal finish.
private void warnTtsError() {
    String url = state.ttsUrl ?: ""
    String hint = ""
    if (!settings.ttsFromFiles) hint = " - if short announcements are silent, turn on 'Play announcements from File Manager' in this device's preferences"
    else if (!url.contains("/local/")) hint = " - it was not played from File Manager; see the earlier localTtsUrl/uploadTtsFile message"
    logWarn "TTS: the speaker reported an error playing the announcement, it may not have been heard (${url})${hint}"
}

private void handleMediaError(Map p) {
    logWarn "media error: ${p.type} ${p}"
    if (!state.ttsActive) { imageLoadFailed(p); return }
    // an error for another request (e.g. a picture the announcement replaced while it was loading) must not end the
    // announcement. No requestId, or none recorded (hub restarted mid-announcement): treat it as ours, as before.
    Integer ttsReq = (Integer) ttsLoadReq[device.id as String]
    if (p.requestId && ttsReq != null && (p.requestId as Integer) != ttsReq) {
        logDebug "media error is for request ${p.requestId}, not the announcement's (${ttsReq}) - ignored"
        return
    }
    // a failed silent lead-in must not abort the announcement - play it directly instead
    if (state.ttsPhase == "preroll") loadTtsNow()
    else finishTts()
}

private void handlePeerClose(String src) {
    logDebug("peer CLOSE from ${src}")
    if (src == state.transportId) {
        // app-level virtual connection dropped
        state.transportId = null; state.mediaSessionId = null
        if (state.conn == "APP_CONNECTED") setConn("READY", "peer closed transport")
        sendReceiverGetStatus()
    } else if (src == RECV) {
        handleSocketDown("peer-close")
    }
}

private void clearNowPlaying() {
    ["mediaTitle", "mediaArtist", "mediaAlbum", "mediaSeries", "mediaEpisode", "albumArtUrl", "mediaContentId", "trackDescription"].each {
        sendEventIfChanged(it, NO_MEDIA)
    }
    sendEventIfChanged("trackData", "{}")   // JSON attribute: reset to an empty object ("" wouldn't parse for consumers)
    sendEventIfChanged("mediaDuration", 0)
    sendEventIfChanged("mediaPosition", 0)
}

// on-demand mode: if not keeping alive and nothing pending, drop the socket shortly after a read
private void maybeIdleDisconnect() {
    if (isKeepAlive()) return
    if (state.ttsActive) return
    if (state.pendingActions && !state.pendingActions.isEmpty()) return
    runIn(12, "idleDisconnect")
}

def idleDisconnect() {
    if (isKeepAlive() || state.ttsActive) return
    if (state.pendingActions && !state.pendingActions.isEmpty()) return
    logDebug("idleDisconnect")
    closeSocket()
}

// ============================================================================
// CASTV2 codec (hand-rolled; only CastMessage exists on the wire)
// ============================================================================
private byte[] encodeVarint(long v) {
    List<Integer> out = []
    long n = v
    while (true) {
        int b = (int) (n & 0x7F)
        n = n >>> 7
        if (n != 0) { out << (b | 0x80) } else { out << b; break }
    }
    byte[] r = new byte[out.size()]
    for (int i = 0; i < out.size(); i++) r[i] = (byte) out[i]
    return r
}

// returns [value(long), nextPos(int)] or null if the buffer is truncated
private List decodeVarint(byte[] buf, int pos) {
    long result = 0; int shift = 0; int p = pos
    while (true) {
        if (p >= buf.length) return null
        int b = buf[p] & 0xFF; p++
        result |= ((long) (b & 0x7F)) << shift
        if ((b & 0x80) == 0) break
        shift += 7
        if (shift > 63) return null
    }
    return [result, p]
}

private byte[] encodeVarintField(int fieldNo, long v) {
    byte tag = (byte) ((fieldNo << 3) | 0)
    return concatBytes([[tag] as byte[], encodeVarint(v)])
}

private byte[] encodeLenDelim(int fieldNo, String s) {
    byte[] utf8 = (s ?: "").getBytes("UTF-8")     // UTF-8 byte length is load-bearing (never str.length())
    byte tag = (byte) ((fieldNo << 3) | 2)
    return concatBytes([[tag] as byte[], encodeVarint((long) utf8.length), utf8])
}

private byte[] encodeCastMessage(String srcId, String dstId, String namespace, String jsonPayload) {
    return concatBytes([
        encodeVarintField(1, 0L),          // protocol_version = CASTV2_1_0
        encodeLenDelim(2, srcId),
        encodeLenDelim(3, dstId),
        encodeLenDelim(4, namespace),
        encodeVarintField(5, 0L),          // payload_type = STRING
        encodeLenDelim(6, jsonPayload)
    ])
}

private Map decodeCastMessage(byte[] body) {
    Map m = [source_id: null, dest_id: null, namespace: null, payload_utf8: null]
    int p = 0
    while (p < body.length) {
        List tagRes = decodeVarint(body, p); if (tagRes == null) break
        long tag = (long) tagRes[0]; p = (int) tagRes[1]
        int field = (int) (tag >>> 3)
        int wtype = (int) (tag & 0x7)
        switch (wtype) {
            case 0:  // varint
                List v = decodeVarint(body, p); if (v == null) return m; p = (int) v[1]
                break
            case 2:  // length-delimited
                List lenRes = decodeVarint(body, p); if (lenRes == null) return m
                int len = (int) lenRes[0]; int start = (int) lenRes[1]
                if (len < 0 || start + len > body.length) return m
                if (field in [2, 3, 4, 6]) {
                    String s = new String(body, start, len, "UTF-8")
                    if (field == 2) m.source_id = s
                    else if (field == 3) m.dest_id = s
                    else if (field == 4) m.namespace = s
                    else if (field == 6) m.payload_utf8 = s
                }
                p = start + len
                break
            case 5: p += 4; break     // fixed32 (unused) - skip
            case 1: p += 8; break     // fixed64 (unused) - skip
            default: return m
        }
    }
    return m
}

private byte[] int32BE(long v) {
    return [(byte) ((v >> 24) & 0xFF), (byte) ((v >> 16) & 0xFF), (byte) ((v >> 8) & 0xFF), (byte) (v & 0xFF)] as byte[]
}

private long readInt32BE(byte[] buf, int off) {
    return ((buf[off] & 0xFFL) << 24) | ((buf[off + 1] & 0xFFL) << 16) | ((buf[off + 2] & 0xFFL) << 8) | (buf[off + 3] & 0xFFL)
}

// the + operator on byte[] is unreliable in the Hubitat sandbox (see FireTV driver)
private byte[] concatBytes(List<byte[]> arrays) {
    int total = 0
    for (byte[] a : arrays) { if (a) total += a.length }
    byte[] result = new byte[total]
    int pos = 0
    for (byte[] a : arrays) {
        if (a) { for (int i = 0; i < a.length; i++) { result[pos++] = a[i] } }
    }
    return result
}

// ============================================================================
// util
// ============================================================================
private boolean isConnectedState() { return state.conn in ["TP_CONNECTING", "READY", "APP_LAUNCHING", "APP_CONNECTED"] }

// single writer for the connection state machine: logs every transition (debug) so a device wedged in a
// falsely-"connected" state (e.g. stuck APP_CONNECTED while announcements silently fail) is visible in the
// logs. The optional reason gives context for the move.
private void setConn(String newState, String why = null) {
    connNow[device.id as String] = newState
    String old = state.conn ?: "IDLE"
    state.conn = newState
    if (old != newState) logDebug("conn: ${old} -> ${newState}${why ? " (${why})" : ""}")
}

private String mapPlayerState(String ps) {
    switch (ps) {
        case "PLAYING":   return "playing"
        case "PAUSED":    return "paused"
        case "BUFFERING": return "buffering"
        default:          return "stopped"
    }
}

private void sendEventIfChanged(String name, def value, String unit = null) {
    if (value == null) return
    if (device.currentValue(name)?.toString() != value.toString()) {
        if (unit) sendEvent(name: name, value: value, unit: unit)
        else sendEvent(name: name, value: value)
    }
}

private boolean isEmpty(def v) { return v == null || (v instanceof String && v.trim().isEmpty()) }

private void logTrace(msg) { if (state.debug == true) logAt('trace', msg) }
private void logDebug(msg) { if (state.debug == true) logAt('debug', msg) }
private void logInfo(msg)  { logAt('info',  msg) }
private void logWarn(msg)  { logAt('warn',  msg) }
private void logError(msg) { logAt('error', msg) }
// every line is prefixed "GC+ [<device name>] " so the Hubitat Logs text-filter "GC+" shows the whole
// integration (app + all children) in one view, each line self-identifying its device.
// see the app's logAppAt: a computed method name (log."${level}") is blocked by the Hubitat sandbox
private void logAt(String level, msg) {
    String out = "GC+ [${device.displayName}] ${msg}"
    switch (level) {
        case 'trace': log.trace(out); break
        case 'debug': log.debug(out); break
        case 'warn':  log.warn(out);  break
        case 'error': log.error(out); break
        default:      log.info(out)
    }
}
