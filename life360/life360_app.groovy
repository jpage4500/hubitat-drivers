import java.net.http.HttpTimeoutException
import java.net.SocketTimeoutException
import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap

// Memory-only values (lastMembersPollMs, fastTimerOn, inTransit-<memberId>, timingSinceMs, lastFetch-<memberId>, forceUpdate-<memberId>, etagChangedMs-<memberId>, locTs-<memberId>, noEtagWarnMs), keyed "<appId>-<name>" (use rtGet/rtSet). Lost on reboot, which is right: the roster refreshes and the unchanged-etag clock restarts.
@Field static final ConcurrentHashMap RUNTIME = new ConcurrentHashMap()
// Timing Stats, keyed "<appId>-<function>": [runs, totalMs, maxMs]. Memory-only, collected only with timingStats on.
@Field static final ConcurrentHashMap TIMING = new ConcurrentHashMap()

@Field static final int    TOKEN_EXPIRED_POLL_SECS         = 300   // slow-poll rate when token is flagged expired
@Field static final int    AUTH_FAIL_THRESHOLD             = 3     // consecutive 401/403s before flagging token expired
@Field static final int    DEFAULT_POLL_SECS               = 30    // fallback when pollFreq is unset/invalid
@Field static final int    HTTP_TIMEOUT_SECS               = 30    // default HTTP request timeout
@Field static final int    SECS_PER_MIN                    = 60    // boundary between seconds and minutes cron expressions
@Field static final int    SECS_PER_HOUR                   = 3600  // seconds per hour
@Field static final int    RATE_LIMIT_BUFFER_SECS          = 10    // extra seconds added to Retry-After on 429
@Field static final int    RATE_LIMIT_FALLBACK_SECS        = 60    // fallback Retry-After when header is absent
@Field static final int    RATE_LIMIT_MAX_SECS             = 900   // cap on Retry-After
@Field static final int    FORCE_UPDATE_FETCH_DELAY_SECS   = 6     // seconds to wait after force-update before re-fetching (~5s for Life360 to push fresh GPS)
@Field static final int    CIRCLES_API_VERSION             = 4     // Life360 API version for the /circles endpoint
@Field static final int    MAX_BACKOFF_SHIFT               = 6     // max bit-shift for exponential backoff (caps at 2^6 = 64× base interval)
@Field static final int    MEMBERS_REFRESH_SECS            = 900   // how often the roster (/members) is re-read — membership rarely changes, so never hit it faster than this even at a fast pollFreq
@Field static final int    MEMBERS_RETRY_NO_ROSTER_SECS    = 300   // retry rate while there is no roster yet
@Field static final int    STALE_ETAG_SECS                 = 240   // unchanged etag this long (a moving phone's fixes are at most ~60 s apart) and Life360 still says in transit -> Early Parked Detection (if on) shows inTransit false
@Field static final String LIFE360_BASE_URL_V3             = "https://api-cloudfront.life360.com/v3"
@Field static final String LIFE360_BASE_URL_V4             = "https://api-cloudfront.life360.com/v4"
@Field static final String LIFE360_BASE_URL_V6             = "https://api-cloudfront.life360.com/v6"
@Field static final double PLACE_MIN_ACCURACY_M            = 100d  // Place Alerts: a fix less accurate than max(place radius, this) can't decide in or out
@Field static final double PLACE_EXIT_BUFFER_M             = 50d   // Place Alerts: leaving needs radius + max(this, 25% of radius), so edge jitter doesn't flip in and out
@Field static final long   PLACE_FLUSH_LATE_MS             = 15000L // Place Alerts: the slow tick sends a held alert its own job has missed by this much
@Field static final int    PLACE_POLL_SLACK_SECS           = 30    // Place Alerts: an alert is held at least one poll interval plus this, so the next reply can cancel it
@Field static final int    PLACE_ALERT_LOG_SIZE            = 5     // Place Alerts: recent alerts kept for the status section
@Field static final double EARTH_RADIUS_M                  = 6372800d  // mean Earth radius, same value as the driver's haversine
@Field static final String PLACE_ARRIVE_MSG                = "%name% arrived at %place%"
@Field static final String PLACE_LEAVE_MSG                 = "%name% left %place%"
@Field static final Map    PLACE_ALERT_EVENTS              = [arrive: "Arrives", leave: "Leaves"]
@Field static final Map    PLACE_ALERT_DAYS                = ["1": "Monday", "2": "Tuesday", "3": "Wednesday", "4": "Thursday", "5": "Friday", "6": "Saturday", "7": "Sunday"]
// Settings of one Place Alert (name -> input type), stored as "pa<id>_<name>". Used to copy and remove an alert.
@Field static final Map    PLACE_ALERT_SETTINGS            = [members: "enum", events: "enum", places: "enum", limit: "enum", days: "enum", from: "time", to: "time", modes: "mode",
                                                              devices: "capability.notification", arriveMsg: "text", leaveMsg: "text", on: "bool"]

// Per-member state key prefixes, by scope. SESSION keys (backoff) are dropped on auth failure
// and reboot (clearSessionCache); IDENTITY keys, including etags, outlive both. Removing a member drops
// both (cleanupMemberState). Single source of truth so the two cleanup paths can't drift.
@Field static final List<String> MEMBER_STATE_PREFIXES_SESSION  = ["transientCount-", "transientUntilMs-"]
@Field static final List<String> MEMBER_STATE_PREFIXES_IDENTITY = ["etag-", "inTransit-", "placesIn-", "placePending-"]

// 5xx statuses that are a permanent server-side "no" rather than a blip worth retrying. Every
// other 5xx — Life360 origin 500/502/503/504 and the Cloudflare edge codes 520-530 — heals on
// its own. See isTransientStatus().
@Field static final List<Integer> PERMANENT_5XX = [501, 505]

// 4xx statuses that are really a server-side blip: 408 Request Timeout is Life360 giving up on a
// slow request, and the next poll succeeds. See isTransientStatus().
@Field static final List<Integer> TRANSIENT_4XX = [408]

/**
 * ------------------------------------------------------------------------------------------------------------------------------
 * ** LIFE360+ Hubitat App **
 * Life360 companion app to track members' location in your circle
 * - Community discussion: https://community.hubitat.com/t/release-life360/118544
 *
 * Changelog: see CHANGELOG.md alongside this file
 *   https://github.com/jpage4500/hubitat-drivers/blob/master/life360/CHANGELOG.md
 *
 * NOTE: This is a re-write of Life360+, which was just a continuation of "Life360 with States" -> https://community.hubitat.com/t/release-life360-with-states-track-all-attributes-with-app-and-driver-also-supports-rm4-and-dashboards/18274
 * - please see that thread for full history of this app/driver
 * ------------------------------------------------------------------------------------------------------------------------------
 **/

definition(
    name: "Life360+",
    namespace: "jpage4500",
    author: "Joe Page",
    description: "Life360 companion app to track members' location in your circle",
    category: "",
    iconUrl: "",
    iconX2Url: "",
    menu: "Integrations",
    singleInstance: true,
    importUrl: "https://raw.githubusercontent.com/jpage4500/hubitat-drivers/master/life360/life360_app.groovy",
    oauth: [
        displayName: "Life360+",
        displayLink: ""
    ]
)

preferences {
    page(name: "mainPage")
    page(name: "setupPage")
    page(name: "advancedPage")
    page(name: "placeAlertsPage")
    page(name: "placeAlertPage")
}

mappings {
    // map view showing all selected members
    path("/view") {
        action: [
            GET: "renderView"
        ]
    }
}

/**
 * Main page: a status line, Setup (STEP 1–5 inline until setup is complete, then a link to setupPage),
 * Polling, a Place Alerts link (once setup is complete), Notifications (token-expiry alerts), Map View, and a
 * link to advancedPage.
 * Setting names are the same on every page; Hubitat stores settings by name, not by page.
 */
def mainPage() {
    consumeButtonResults()
    boolean setupDone = isSetupComplete()
    dynamicPage(name: "mainPage", install: true, uninstall: true) {
        section() {
            instructionsLink()
            showMessage(state.message)
            if (setupDone) {
                paragraph statusLine()
                input("fetchLocationsBtn", "button", title: "Refresh Now")
            }
        }

        if (setupDone) {
            section(header("Setup")) {
                href name: "setupHref", page: "setupPage", title: "Setup \u2713", description: "Access token, circle, home and members", width: 6
            }
        } else {
            setupSections("mainPage")
        }

        section(header("Polling") + scrollToTopOnOpen("mainPage")) {
            input(name: "pollFreq", type: "enum", title: "Default Refresh Rate", required: true, defaultValue: "60", width: 6, options: ['10': '10 seconds', '15': '15 seconds', '30': '30 seconds', '60': '1 minute', '180': '3 minutes', '300': '5 minutes', '0': 'Disabled'])
            input(name: "dynamicPolling", type: "bool", defaultValue: false, submitOnChange: true, title: "Enable Dynamic Polling", description: "Increase polling frequency to 'Dynamic Refresh Rate' when a member is in motion. Polling returns to 'Default Refresh Rate' once they've stopped. Only engages when the Dynamic Refresh Rate is faster than the Default Refresh Rate.")
            if (settings.dynamicPolling) {
                input(name: "dynamicPollFreq", type: "enum", title: "Dynamic Refresh Rate", required: false, defaultValue: "20", width: 6, options: ['5': '5 seconds', '10': '10 seconds', '20': '20 seconds', '30': '30 seconds'])
            }
            input(name: "parkedClamp", type: "bool", defaultValue: false, title: "Early Parked Detection", description: "Show a phone as not moving sooner: when Life360 still says moving but has sent nothing new for 4 minutes and the last speed was under 3.5 mph. A phone showing not moving only shows a start at 1 mph or faster, which ignores 0 mph moving blips, or 3.5 mph if this setting parked it. Each member device can override this.")
        }

        if (setupDone) {
            section(header("Place Alerts")) {
                href name: "placeAlertsHref", page: "placeAlertsPage", title: "Place Alerts", description: placeAlertsSummary(), width: 6
            }
        }

        // On the main page, not Advanced: these alerts only help if they were set up before the token expires
        section(header("Notifications")) {
            input(name: "notifyTokenExpiry", type: "bool", defaultValue: true, submitOnChange: true, title: "Enable Token Expiry Notifications", description: "Master switch for token-expiry alerts. Turn off to silence all alerts without removing your notification devices.")
            if (settings.notifyTokenExpiry != false) {
                input(name: "notifyDevices", type: "capability.notification", title: "Notify Device on Token Failure", multiple: true, required: false, width: 6, description: "Devices to notify when the Life360 access token appears expired/revoked. Useful so you know to re-paste a fresh token without watching the logs.", submitOnChange: true)
                if (!isEmpty(settings.notifyDevices)) {
                    paragraph ""   // full-width spacer forces the dropdown onto its own row, below the device selector
                    input(name: "notifyRepeatHours", type: "enum", title: "Repeat Reminder Every", defaultValue: "never", width: 6, options: ['never': 'Never (notify once)', '2': '2 hours', '6': '6 hours', '12': '12 hours', '24': '24 hours', '48': '48 hours'])
                }
            }
        }

        section(header("Map View")) {
            String viewUrl = getViewUrl()
            if (viewUrl) {
                paragraph "<a href='${viewUrl}' target='_blank'>Open Map View</a><br><small style='color:#888'>${viewUrl}</small>"
                input("revokeViewLinkBtn", "button", title: "Revoke Map Link")
            } else {
                input("generateViewLinkBtn", "button", title: "Generate Map Link")
                paragraph "<small style='color:#888'>In Apps Code, open the \u22ee menu (top-right of the editor) and enable OAuth, then click 'Generate Map Link'.</small>"
            }
        }

        section(header("More")) {
            href name: "advancedHref", page: "advancedPage", title: "Advanced Settings", description: "Units, map provider, logging and troubleshooting", width: 6
        }
    }
}

/**
 * Place Alerts: the list of alerts, each opening placeAlertPage, then the settings they all share.
 * Detection runs in checkPlaceAlerts() on every new location fix.
 */
def placeAlertsPage() {
    consumeButtonResults()
    if (state.placeAlertIds != null) tidyPlaceAlerts()   // null: the earlier single setup is still being converted, see convertSinglePlaceAlert()
    List alerts = placeAlerts()
    dynamicPage(name: "placeAlertsPage", title: "Place Alerts") {
        section() {
            applyNote()
        }
        section(header("Place Alerts") + scrollToTopOnOpen("placeAlertsPage")) {
            paragraph "<small style='color:#666'>Get a notification when a member arrives at or leaves a Life360 Place. Create places and set their size in the Life360 app.</small>"
            input(name: "placeAlertsEnabled", type: "bool", defaultValue: false, submitOnChange: true, title: "Enable Place Alerts")
            if (settings.placeAlertsEnabled) {
                alerts.each { alert ->
                    href name: "placeAlertHref${alert.id}", page: "placeAlertPage", params: [alertId: alert.id], title: linkText(placeAlertTitle(alert)), description: linkText(placeAlertDetail(alert))
                }
                int nextId = ((alerts*.id).max() ?: 0) + 1
                href name: "placeAlertAddHref", page: "placeAlertPage", params: [alertId: nextId], title: "+ Add an Alert", description: "Choose members, when to alert, and places"
                if (alerts.size() > 1) paragraph "<small style='color:#666'>If one arrival matches two alerts, each device is notified once, with the message from the higher alert.</small>"
            }
        }

        if (settings.placeAlertsEnabled) {
            section(header("Used by Every Alert")) {
                input(name: "placeAlertDevices", type: "capability.notification", title: "Notify Devices", multiple: true, required: false, submitOnChange: true, width: 6)
                paragraph "<small style='color:#666'>An alert can pick its own devices instead.</small>"   // full width: the messages start on their own row
                input(name: "placeArriveMsg", type: "text", title: "Arrive Message", defaultValue: PLACE_ARRIVE_MSG, required: false, submitOnChange: true, width: 6)
                input(name: "placeLeaveMsg", type: "text", title: "Leave Message", defaultValue: PLACE_LEAVE_MSG, required: false, submitOnChange: true, width: 6)
                paragraph "<small style='color:#666'>Fill-ins: %name% (the member's first name), %place%, %time%</small>"
                input(name: "placeAlertShortStop", type: "enum", title: "Ignore Short Stops", defaultValue: "2", width: 6, options: ["0": "Off", "1": "1 minute", "2": "2 minutes", "5": "5 minutes", "10": "10 minutes"])
                paragraph "<small style='color:#666'>If a member leaves a place within this time of arriving, no alerts are sent. This stops driving past a place from sending false alerts. Arrive alerts wait this long before they're sent.</small>"
                input(name: "placeAlertShortTrip", type: "enum", title: "Ignore Short Trips", defaultValue: "2", width: 6, options: ["0": "Off", "1": "1 minute", "2": "2 minutes", "5": "5 minutes", "10": "10 minutes"])
                paragraph "<small style='color:#666'>If a member leaves a place and comes back within this time, no alerts are sent. This stops GPS drift at the edge of a place from sending false alerts. Leave alerts wait this long before they're sent.<br>Both waits last at least until the next location check, so they can be longer with a slow refresh rate.</small>"
            }

            section(header("Status")) {
                paragraph placeStatusHtml()
            }
        }
    }
}

/**
 * One Place Alert: who, when and where, then optional limits, devices and messages. Opened from
 * placeAlertsPage with the alert's id; an id not in the list yet starts a new alert.
 */
def placeAlertPage(params) {
    consumeButtonResults()
    Integer id = openedPlaceAlertId(params)
    boolean removed = id != null && (state.placeAlertRemoved?.id as Integer) == id
    boolean created = id != null && !removed && addPlaceAlert(id)
    Map alert = (id != null) ? placeAlert(id) : null
    if (created) alert.events = ["arrive"]   // the setting just written may not be readable until the next render

    dynamicPage(name: "placeAlertPage", title: "Place Alert") {
        if (alert == null) {
            section() {
                paragraph "Go back to Place Alerts and choose an alert."
            }
        } else if (removed) {
            section(scrollToTopOnOpen("placeAlertRemoved")) {
                paragraph "<b>Alert removed</b><br>${htmlText(placeAlertTitle(alert))}"
                input("placeAlertUndoBtn_${id}", "button", title: "Undo")
            }
        } else {
            String prefix = "pa${id}_"
            section(scrollToTopOnOpen("placeAlertPage")) {
                paragraph "<div style='border:1px solid #b9a3f5;background:#f6f2ff;border-radius:4px;padding:12px 16px'>" +
                    "<div style='font-size:20px;line-height:1.3'>${htmlText(placeAlertTitle(alert))}</div>" +
                    "<div style='color:#4d4d4d;margin-top:4px'>${htmlText(placeAlertDetail(alert))}</div></div>"
            }
            section(header("Who, When and Where")) {
                Map placeOptions = (state.places ?: []).collectEntries { [it.id, it.name] }.sort { a, b -> a.value <=> b.value }
                paragraph "<small style='color:#666'>Check one or more in each. Any match sends an alert.</small>"
                input(name: prefix + "members", type: "enum", title: "Members", multiple: true, required: false, options: trackedMemberOptions(), submitOnChange: true, width: 4)
                input(name: prefix + "events", type: "enum", title: "Alert When", multiple: true, required: false, defaultValue: created ? ["arrive"] : null, options: PLACE_ALERT_EVENTS, submitOnChange: true, width: 4)
                input(name: prefix + "places", type: "enum", title: "Places", multiple: true, required: false, options: placeOptions, submitOnChange: true, width: 4)
                input("refreshPlacesBtn", "button", title: "Refresh Places")
                if (state.placesRefreshStatus) paragraph state.placesRefreshStatus
                paragraph "<small style='color:#666'>${placeOptions.size()} places in Life360. New places show up here within about 15 minutes, or tap Refresh Places.</small>"
            }

            section(header("Options")) {
                paragraph "<small style='color:#666'>You can skip all of these.</small>"
                input(name: prefix + "limit", type: "enum", title: "Only During", defaultValue: "any", required: false, options: ["any": "Any time", "time": "Certain days and times", "mode": "Certain hub modes"], submitOnChange: true, width: 6)
                paragraph ""   // full-width spacer: the fields for this choice start on their own row
                if (alert.limit == "time") {
                    input(name: prefix + "days", type: "enum", title: "Days", multiple: true, required: false, options: PLACE_ALERT_DAYS, submitOnChange: true, width: 4)
                    input(name: prefix + "from", type: "time", title: "From", required: false, submitOnChange: true, width: 4)
                    input(name: prefix + "to", type: "time", title: "To", required: false, submitOnChange: true, width: 4)
                    paragraph "<small style='color:#666'>Leave Days empty for every day. This checks when the member arrived or left, not when the alert is sent. A time range can run past midnight.</small>"
                } else if (alert.limit == "mode") {
                    input(name: prefix + "modes", type: "mode", title: "Modes", multiple: true, required: false, submitOnChange: true, width: 6)
                    paragraph "<small style='color:#666'>This checks the hub's mode when the member arrived or left.</small>"
                }
                input(name: prefix + "devices", type: "capability.notification", title: "Notify Devices", multiple: true, required: false, submitOnChange: true, width: 6)
                paragraph "<small style='color:#666'>Leave empty to use the same devices as other alerts.</small>"
                if (alert.events.contains("arrive")) input(name: prefix + "arriveMsg", type: "text", title: "Arrive Message", required: false, submitOnChange: true, width: 6)
                if (alert.events.contains("leave")) input(name: prefix + "leaveMsg", type: "text", title: "Leave Message", required: false, submitOnChange: true, width: 6)
                paragraph "<small style='color:#666'>Leave empty to use the same message as other alerts. Fill-ins: %name% (the member's first name), %place%, %time%</small>"
                input(name: prefix + "on", type: "bool", title: "Alert Is On", defaultValue: true, submitOnChange: true)
            }

            section() {
                input("placeAlertTestBtn_${id}", "button", title: "Send Test Alert", width: 4)
                input("placeAlertCopyBtn_${id}", "button", title: "Copy This Alert", width: 4)
                input("placeAlertRemoveBtn_${id}", "button", title: "Remove Alert", width: 4)
                if (state.placeAlertStatus) paragraph state.placeAlertStatus
            }
        }
    }
}

/**
 * STEP 1–5 on their own page, reached from the main page once setup is complete.
 */
def setupPage() {
    consumeButtonResults()
    dynamicPage(name: "setupPage", title: "Setup") {
        section() {
            instructionsLink()
            showMessage(state.message)
            applyNote()
        }
        setupSections("setupPage")
    }
}

/**
 * Settings that are set once or only used for troubleshooting: units, map provider, logging,
 * Force Update and diagnostics.
 */
def advancedPage() {
    consumeButtonResults()
    dynamicPage(name: "advancedPage", title: "Advanced Settings") {
        section() {
            applyNote()
        }
        section(header("Units") + scrollToTopOnOpen("advancedPage")) {
            input(name: "logUnits", type: "enum", defaultValue: "life360", title: "Units (all members)",
                description: "Units for speed and distance in logs and device attributes. Overrides each member device's own setting when set to anything other than 'Follow Life360 app'.",
                options: ["life360": "Follow Life360 app (recommended)", "hubitat": "Follow Hubitat system (\u00b0F \u2192 miles, \u00b0C \u2192 km)", "imperial": "Miles / mph", "metric": "Kilometers / kph"])
        }

        section(header("Map Provider")) {
            input(name: "googleMapsApiKey", type: "text", title: "Google Maps API Key (optional)", required: false, defaultValue: "", submitOnChange: true, width: 6)
            paragraph "<small style='color:#666'>If a Google Maps API Key is set, the map view uses Google Maps. Otherwise OpenStreetMap is used (no key required).<br><b style='color:#a00'>Security:</b> the key is embedded in the page HTML and visible to anyone who can load the map. Restrict it in Google Cloud Console (APIs &amp; Services --> Credentials) with HTTP-referrer + API restrictions so a leaked key can't be abused.</small>"
        }

        section(header("Logging")) {
            paragraph "<small style='color:#666'>Controls what appears in Hubitat's app/device logs. Turn the privacy switches OFF when sharing logs publicly.</small>"
            input(name: "logEnable", type: "bool", defaultValue: false, submitOnChange: true, title: "Enable Debug Logging", description: "Enable extra logging for debugging.")
            input(name: "logHeartbeat", type: "bool", defaultValue: true, submitOnChange: true, title: "Heartbeat Logging")
            paragraph "<small style='color:#666'>On: A heartbeat line is logged after each routine roster refresh, about every 15 minutes (member count and connection summary). Not logged on Done or Fetch Members.<br>Off: No heartbeat line.</small>"
            input(name: "logDrivingTransitions", type: "bool", defaultValue: true, submitOnChange: true, title: "Driving Logging")
            paragraph "<small style='color:#666'>On: Each poll of a member in motion is logged.<br>Off: Only when a member starts or stops moving is logged.</small>"
            input(name: "logShowNames", type: "bool", defaultValue: true, submitOnChange: true, title: "Include Names and Places in Logs", description: "When on, logs show member/place/circle names. Turn off for privacy (UUIDs only) \u2014 useful when sharing logs for debugging.")
            input(name: "logShowMapsLink", type: "bool", defaultValue: true, submitOnChange: true, title: "Include Google Maps Link in Logs", description: "When a member moves, include a clickable Google Maps link to their coordinates in the info log. Turn off to keep coordinates out of logs.")
        }

        section(header("Troubleshooting")) {
            boolean showForceUpdate = !isEmpty(access_token) && !isEmpty(settings.users) && !isEmpty(state.members)
            if (showForceUpdate) {
                paragraph subHeader("Force Update", true)
                paragraph "<small style='color:#666'>Push a location-update request to a member's phone. Life360 will ask the device for a fresh GPS fix (~5 seconds).</small>"
                input "forceUpdateMember", "enum", multiple: false, required: false, title: "Member", options: trackedMemberOptions(), submitOnChange: true, width: 6
                input("forceUpdateBtn", "button", title: "Force Update")
                if (state.forceUpdateStatus) paragraph state.forceUpdateStatus
            }

            paragraph subHeader("Diagnostics", !showForceUpdate)
            input(name: "logRawPayload", type: "bool", defaultValue: false, submitOnChange: true, title: "Log Raw API Diagnostics", description: "Verbose. Logs sensitive data (GPS, partial token, cookies, payloads). Debug only \u2014 don't share resulting logs.")
            input(name: "timingStats", type: "bool", defaultValue: false, submitOnChange: true, title: "Collect Timing Stats", description: "Count and time the app's main functions, in memory only. Resets on reboot or when turned off.")
            if (settings.timingStats) paragraph timingTable() else if (rtGet("timingSinceMs") != null) clearTiming()
        }
    }
}

/**
 * STEP 1–5 sections, shown inline on the main page until setup is complete and on setupPage after that.
 * Called from inside a dynamicPage closure.
 * @param pageName - the page showing the steps, for scrollToTopOnOpen()
 */
private void setupSections(String pageName) {
    section(header("STEP 1: Access Token") + scrollToTopOnOpen(pageName)) {
        input 'access_token', 'text', title: 'Access Token', required: true, defaultValue: '', submitOnChange: true, width: 6
        if (!isEmpty(access_token)) {
            input("checkTokenBtn", "button", title: "Check Token")
            if (state.tokenStatus) paragraph state.tokenStatus
        }
    }

    if (!isEmpty(access_token)) {
        section(header("STEP 2: Life360 Circles")) {
            input("fetchCirclesBtn", "button", title: "Fetch Circles")

            if (!isEmpty(state.circles)) {
                input "circle", "enum", multiple: false, required: true, title: "Life360 Circle", options: state.circles.collectEntries { [it.id, it.name] }, submitOnChange: true, width: 6
            }
        }

        section(header("STEP 3: Select HOME")) {
            input("fetchPlacesBtn", "button", title: "Fetch Places")

            if (!isEmpty(state.places)) {
                paragraph "Please select the ONE Life360 Place that matches your Hubitat location: ${location.name}"
                def thePlaces = state.places.collectEntries { [it.id, it.name] }
                def sortedPlaces = thePlaces.sort { a, b -> a.value <=> b.value }
                input "place", "enum", multiple: false, required: true, title: "Life360 Places: ", options: sortedPlaces, submitOnChange: true, width: 6
            }
        }

        section(header("STEP 4: Select Members to track")) {
            input("fetchMembersBtn", "button", title: "Fetch Members")

            if (!isEmpty(state.members)) {
                def theMembers = state.members.collectEntries { [it.id, "${it.firstName ?: ''} ${it.lastName ?: ''}".trim() ?: it.id] }
                def sortedMembers = theMembers.sort { a, b -> a.value <=> b.value }
                input "users", "enum", multiple: true, required: false, title: "Life360 Members: ", options: sortedMembers, submitOnChange: true, width: 6
            }
        }

        section(header("STEP 5: Verify Connectivity")) {
            paragraph "<small style='color:#666'>Pulls current data for every selected member. Use this to confirm setup before saving.  If it fails, check the access token (STEP 1) and try again.</small>"
            input("fetchLocationsBtn", "button", title: "Fetch Locations")
            Long lastSuccessMs = state.lastSuccessMs as Long
            if (lastSuccessMs) {
                paragraph "<small style='color:#080'>&#10003; Last successful fetch: ${ageText(lastSuccessMs)}</small>"
                if (!isAppInstalled()) paragraph "<b>Press Done to finish installing.</b> Member devices are created and polling starts after that."
            }
        }
    }
}

/**
 * Heading for a group of options inside one section (e.g. the parts of Troubleshooting). Every group after
 * the first gets a divider line above it, so each group's options read as one block.
 */
private static String subHeader(String text, boolean first = false) {
    String divider = first ? "" : "border-top:1px solid #d0d0d0;margin-top:14px;padding-top:18px;"
    return "<div style='${divider}font-size:15px;font-weight:bold;color:#5b34d6'>${text}</div>"
}

/**
 * Hubitat swaps pages in place and keeps the content area's scroll position, so a page opened from a link
 * near the bottom of another page starts part-way down. This script scrolls to the top when a different
 * page is shown, but not when the same page re-renders after a submitOnChange input, so changing a
 * setting doesn't jump the page. Put it in one section title per page; a second copy on the same page
 * does nothing.
 * It resets every scrolled ancestor of a hidden marker rather than one container by id, so it keeps working if
 * a firmware update renames or nests the hub's content container. If the hub UI doesn't run the script at all,
 * nothing breaks: the page just opens where it was scrolled.
 */
private static String scrollToTopOnOpen(String pageName) {
    return "<span id='l360top-${pageName}' style='display:none'></span>" +
        "<script>(function(){var p='${pageName}';if(window.l360Page===p)return;window.l360Page=p;" +
        "function go(retry){var m=document.getElementById('l360top-'+p);" +
        "if(!m){if(retry)setTimeout(function(){go(false)},0);return;}" +
        "for(var e=m.parentElement;e;e=e.parentElement){if(e.scrollTop>0)e.scrollTop=0;}window.scrollTo(0,0);}" +
        "go(true);})();</script>"
}

/**
 * Only the main page's Done runs updated(), which adds or removes member devices, pushes new units to
 * phones that haven't moved, and forgets old positions once Place Alerts is off. Done on the other pages
 * just goes back to the main page.
 */
private void applyNote() {
    paragraph "<small style='color:#666'>To apply changes made here, go back to the main page and press <b>Done</b> there too.</small>"
}

private void instructionsLink() {
    href name: "myHref", url: "https://joe-page-software.gitbook.io/hubitat-dashboard/tiles/location-life360/life360+#configuration", title: "Step-by-step instructions", style: "external", width: 6
}

/**
 * One-shot button results: a handler sets a *StatusPending flag so its result survives the single re-render
 * after the press. Every page calls this first, so opening any page afterwards clears the stale result.
 */
private void consumeButtonResults() {
    if (state.tokenStatusPending) {
        state.tokenStatusPending = false
    } else {
        state.tokenStatus = null
    }
    if (state.forceUpdateStatusPending) {
        state.forceUpdateStatusPending = false
    } else {
        state.forceUpdateStatus = null
    }
    if (state.placeAlertStatusPending) {
        state.placeAlertStatusPending = false
    } else {
        state.placeAlertStatus = null
    }
    if (state.placesRefreshStatusPending) {
        state.placesRefreshStatusPending = false
    } else {
        state.placesRefreshStatus = null
    }
}

/**
 * Setup is complete once the app is installed, every STEP has a value, HOME is still one of the fetched
 * places, a location fetch has succeeded, and the token isn't flagged as expired. Until then the main page
 * shows STEP 1–5 inline, as on a first install.
 */
private boolean isSetupComplete() {
    return isAppInstalled() && !isEmpty(settings.access_token) && !isEmpty(settings.circle) && homePlaceExists() &&
        !isEmpty(settings.users) && state.lastSuccessMs != null && !state.tokenLikelyExpired
}

/** False until the first Done, which runs installed(): no devices or polling exist before that. */
private boolean isAppInstalled() {
    return app.getInstallationState() == "COMPLETE"
}

/** False if HOME isn't picked, or was dropped by a later Fetch Places (another circle, or deleted in Life360). */
private boolean homePlaceExists() {
    return !isEmpty(settings.place) && state.places?.any { it.id == settings.place }
}

/**
 * Main page status line once setup is complete: circle, home place, member count and the age of the last
 * successful location fetch.
 */
private String statusLine() {
    String circleName = state.circles?.find { it.id == settings.circle }?.name ?: "Circle"
    String homeName = state.places?.find { it.id == settings.place }?.name ?: "Home"
    int count = settings.users?.size() ?: 0
    String members = (count == 1) ? "1 member" : "${count} members"
    // state.message holds the current error banner (watchdog, rate limit, transient errors), shown just above
    String problem = null
    if (!isEmpty(state.message)) problem = "See message above"
    else if (pollFreqSecs() <= 0) problem = "Polling is disabled"
    else if (isUpdateOverdue()) problem = "No recent update"
    String label = problem ? "<b style='color:#b26a00'>&#9888; ${problem}</b>" : "<b style='color:#2e7d32'>&#10003; Connected</b>"
    String boxColors = problem ? "border:1px solid #ffe0b2;background:#fff8e1" : "border:1px solid #c8e6c9;background:#f1f8f1"
    return "<div style='${boxColors};border-radius:4px;padding:8px 12px'>" +
        "${label} &middot; ${htmlText(circleName)} &middot; Home: ${htmlText(homeName)} &middot; ${members}<br>" +
        "<small style='color:#555'>Last successful update: ${ageText(state.lastSuccessMs as Long)}</small></div>"
}

/**
 * True when about 3 polls in a row (at least 3 minutes) brought no successful fetch. Network failures set no
 * state.message, so this shows them well before the watchdog does. lastSuccessMs is only written about once
 * a minute, hence the 3-minute floor.
 */
private boolean isUpdateOverdue() {
    long ageMs = new Date().getTime() - ((state.lastSuccessMs ?: 0L) as long)
    return ageMs > Math.max(pollFreqSecs() * 3L, 180L) * 1000L
}

/** "36s ago", "4 min ago" or "2 hr ago" for an epoch-ms timestamp. */
private String ageText(Long ms) {
    if (!ms) return "never"
    long ageSec = (long)((new Date().getTime() - ms) / 1000L)
    if (ageSec < SECS_PER_MIN) return "${ageSec}s ago"
    if (ageSec < SECS_PER_HOUR) return "${(long)(ageSec / SECS_PER_MIN)} min ago"
    return "${(long)(ageSec / SECS_PER_HOUR)} hr ago"
}

/** Escapes text from Life360 (circle and place names) for use inside a paragraph's HTML. */
private static String htmlText(String s) {
    if (s == null) return ""
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
}

/**
 * Members tracked in Setup, as dropdown options (memberId -> full name), sorted by name.
 */
private Map trackedMemberOptions() {
    if (isEmpty(settings.users) || isEmpty(state.members)) return [:]
    return state.members
        .findAll { settings.users.contains(it.id) }
        .collectEntries { [it.id, "${it.firstName ?: ''} ${it.lastName ?: ''}".trim() ?: it.id] }
        .sort { a, b -> a.value <=> b.value }
}

private String getViewUrl() {
    if (isEmpty(state.accessToken)) return null
    return "${getFullLocalApiServerUrl()}/view?access_token=${state.accessToken}"
}

/**
 * automatically called when an input:button is pressed
 * @param button name
 */
def appButtonHandler(String button) {
    // Buttons on a Place Alert's page end in its id ("placeAlertRemoveBtn_3"), so they act on the alert shown there
    Integer alertId = null
    if (button.startsWith("placeAlert") && button.contains("_")) {
        alertId = button.substring(button.lastIndexOf("_") + 1).toInteger()
        button = button.substring(0, button.lastIndexOf("_"))
    }
    switch (button) {
        case "fetchCirclesBtn":
            fetchCircles()
            break
        case "fetchPlacesBtn":
            fetchPlaces()
            break
        case "fetchMembersBtn":
            fetchMembers()
            break
        case "fetchLocationsBtn":
            forceNextDeviceUpdate()
            fetchLocations()
            break
        case "generateViewLinkBtn":
            generateViewLink()
            break
        case "revokeViewLinkBtn":
            revokeViewLink()
            break
        case "checkTokenBtn":
            checkToken()
            break
        case "refreshPlacesBtn":
            refreshPlacesFromV6()
            break
        case "placeAlertTestBtn":
            sendTestPlaceAlert(alertId)
            break
        case "placeAlertCopyBtn":
            copyPlaceAlert(alertId)
            break
        case "placeAlertRemoveBtn":
            removePlaceAlert(alertId)
            break
        case "placeAlertUndoBtn":
            undoRemovePlaceAlert(alertId)
            break
        case "forceUpdateBtn":
            forceMemberUpdate(settings.forceUpdateMember)
            app.removeSetting("forceUpdateMember")   // reset the dropdown to blank; it's a fire-once action, not a persisted preference
            break
        default:
            log.warn("appButtonHandler: unhandled:${button}")
    }
}

private void generateViewLink() {
    try {
        if (isEmpty(state.accessToken)) {
            createAccessToken()
        }
    } catch (e) {
        log.error("generateViewLink: failed to create access token \u2014 in Apps Code, open the \u22ee menu (top-right) and enable OAuth first: ${e}")
        state.message = "In Apps Code, open the \u22ee menu (top-right of the editor) and enable OAuth, then try again."
    }
}

private void revokeViewLink() {
    state.accessToken = null
}

def showMessage(text) {
    if (!isEmpty(text)) {
        paragraph("<p style='color:red; font-weight: bold'>${text}</p>")
    }
}

// ---- Token check ------------------------------------------------------------

private void checkToken() {
    state.tokenStatusPending = true   // tell the page to display the result on re-render
    def params = life360Params("/users/me")
    def cookies = state["cookies"]
    if (cookies) params["headers"]["Cookie"] = cookies
    if (getLogRawPayload()) log.trace("checkToken: GET ${params.uri}")
    try {
        httpGet(params) { response ->
            captureCookies(response)
            Integer status = response.status
            if (getLogRawPayload()) log.trace("checkToken: ${status} ${response.data}")
            if (status == 200) {
                def user = response.data
                String name = user?.firstName ?: "unknown"
                log.info("checkToken: valid \u2014 id:${user?.id} name:${user?.firstName} ${user?.lastName} email:${user?.loginEmail}")
                captureUnitOfMeasure(user)
                state.tokenStatus = "<span style='color:#080'>&#10003; Hi ${name}! Your token is valid.</span>"
            } else if (status == 401 || status == 403) {
                log.error("checkToken: AUTH FAILURE (${status}) \u2014 token is likely expired or revoked")
                state.tokenStatus = "<span style='color:#a00'>&#10007; Auth failed (${status}) \u2014 token appears expired or revoked.</span>"
            } else {
                log.error("checkToken: unexpected status:${status}")
                state.tokenStatus = "<span style='color:#a00'>&#10007; Unexpected response (${status}) checking token.</span>"
            }
        }
    } catch (e) {
        log.error("checkToken: error: ${e.message}")
        state.tokenStatus = "<span style='color:#a00'>&#10007; Network error checking token \u2014 ${e.message}</span>"
    }
}

/**
 * Capture the user's units preference from a /users/me (or token) user object.
 * Life360's settings.unitOfMeasure: "i" = imperial (miles/mph), "m" = metric (km/kph).
 * Stored so the driver follows the user's Life360 app setting instead of a local toggle.
 */
private void captureUnitOfMeasure(user) {
    def unit = user?.settings?.unitOfMeasure
    if (unit && unit != state.unitOfMeasure) {
        state.unitOfMeasure = unit
        if (logEnable) log.debug("unitOfMeasure from Life360: ${unit == 'm' ? 'metric (km/kph)' : unit == 'i' ? 'imperial (miles/mph)' : unit}")
    }
}

/**
 * Async refresh of the user's Life360 units preference. Cheap GET /users/me, fire-and-forget;
 * called on install and on Done so units track the account setting without user intervention.
 */
private void refreshUserSettings() {
    if (isEmpty(access_token)) return
    def params = life360Params("/users/me")
    def cookies = state["cookies"]
    if (cookies) params["headers"]["Cookie"] = cookies
    asynchttpGet("handleUserSettingsResponse", params)
}

def handleUserSettingsResponse(response, data) {
    if (!response.status) return
    captureCookiesAsync(response)
    if (getLogRawPayload()) { try { log.trace("refreshUserSettings: ${response.status} ${response.json}") } catch (ignored) {} }
    if (response.status == 200) {
        try {
            captureUnitOfMeasure(response.json)
        } catch (e) {
            log.error("handleUserSettingsResponse: JSON parse error: ${e.message}")
        }
    }
}

/**
 * Resolves the units preference for log/display output, computed once per tick and
 * threaded to all members via ctx.useMiles. Hard overrides return immediately;
 * "life360" defers to the account setting; null means not yet known (driver falls
 * back to its own per-device setting).
 * @return true = miles/mph, false = km/kph, null = not yet known
 */
Boolean getUnitIsMiles() {
    switch (settings.logUnits) {
        case "imperial": return true
        case "metric":   return false
        case "hubitat":  return (location.temperatureScale != "C")
        default: // "life360" — use account setting, null if not yet received
            if (state.unitOfMeasure == 'i') return true
            if (state.unitOfMeasure == 'm') return false
            return null
    }
}

// ---- end Token check --------------------------------------------------------

// ---- Force Update -----------------------------------------------------------

private void forceMemberUpdate(String memberId) {
    if (isEmpty(memberId)) {
        log.warn("forceMemberUpdate: no member selected")
        state.forceUpdateStatus = "<span style='color:#a00'>&#10007; Select a member first.</span>"
        return
    }
    if (isEmpty(circle)) {
        log.warn("forceMemberUpdate: no circle selected")
        state.forceUpdateStatus = "<span style='color:#a00'>&#10007; No circle selected.</span>"
        return
    }
    String memberName = memberDisplayName(memberId)
    String body = groovy.json.JsonOutput.toJson([type: "location"])
    String cookies = state["cookies"]

    if (getLogRawPayload()) log.trace("forceMemberUpdate: POST /circles/${circle}/members/${memberId}/request body:${body}")

    def params = life360Params("/circles/${circle}/members/${memberId}/request")
    params.contentType = "application/json"
    params.body = body
    if (cookies) params["headers"]["Cookie"] = cookies

    state.forceUpdateStatusPending = true
    state.forceUpdateStatus = "<span style='color:#888'>Sending\u2026</span>"
    asynchttpPost("handleForceUpdateResponse", params, [memberId: memberId])
    log.info("forceMemberUpdate: sent for member:${memberName}")
}

def handleForceUpdateResponse(response, Map data) {
    String memberId = data.memberId
    Integer status = response.status
    String memberName = memberDisplayName(memberId)

    if (!status) {
        String errMsg = response.getErrorMessage() ?: "(no details)"
        log.error("forceMemberUpdate: network failure for ${memberName} \u2014 ${errMsg}")
        state.forceUpdateStatus = "<span style='color:#a00'>&#10007; Network error: ${errMsg}</span>"
        return
    }

    captureCookiesAsync(response)

    if (status == 200) {
        def result
        try {
            result = response.json
        } catch (e) {
            log.error("forceMemberUpdate: failed to parse response JSON: ${e.message}")
            state.forceUpdateStatus = "<span style='color:#a00'>&#10007; Parse error in response</span>"
            return
        }
        String requestId = result?.requestId
        String isPollable = result?.isPollable
        if (getLogRawPayload()) log.trace("forceMemberUpdate: 200 ${result}")
        log.info("forceMemberUpdate: SUCCESS member:${memberName} requestId:${requestId} isPollable:${isPollable}")
        state.forceUpdateStatus = "<span style='color:#080'>&#10003; Sent to ${memberName} \u2014 fresh location in ~5s</span>"
        runIn(FORCE_UPDATE_FETCH_DELAY_SECS, "fetchLocations")
    } else if (status == 401 || status == 403) {
        log.error("forceMemberUpdate: AUTH (${status}) member:${memberName} \u2014 token may be expired or revoked")
        state.forceUpdateStatus = "<span style='color:#a00'>&#10007; Auth failed (${status}) \u2014 re-paste access token</span>"
    } else {
        String errMsg = response.getErrorMessage() ?: "(no details)"
        String errBody = null
        try { errBody = response.data?.toString() } catch (ignored) {}
        log.error("forceMemberUpdate: FAILED status:${status} member:${memberName} \u2014 ${errMsg}")
        log.error("forceMemberUpdate: response body: ${errBody ?: '(empty)'}")
        state.forceUpdateStatus = "<span style='color:#a00'>&#10007; Failed (${status}) \u2014 check logs for details</span>"
    }
}

// ---- end Force Update -------------------------------------------------------

def fetchCircles() {
    def params = life360Params("/circles", CIRCLES_API_VERSION)
    if (getLogRawPayload()) log.trace("fetchCircles: GET ${params.uri}")
    try {
        httpGet(params) {
            response ->
                captureCookies(response)
                if (getLogRawPayload()) log.trace("fetchCircles: ${response.status} ${response.data}")
                if (response.status == 200) {
                    state.circles = response.data.circles?.collect { [id: it.id, name: it.name] }
                    if (!state.circles) log.warn("fetchCircles: 0 circles returned \u2014 check that your account belongs to a circle")
                    if (logEnable) log.debug("fetchCircles: ${state.circles?.size() ?: 0} circles: ${state.circles?.collect { showNamesInLogs() ? it.name : it.id }}")
                    state.message = null
                } else if (response.status == 401 || response.status == 403) {
                    log.error("fetchCircles: AUTH (${response.status}) \u2014 token may be expired or revoked")
                    state.message = "fetchCircles: AUTH error (${response.status}) \u2014 re-paste access token"
                } else {
                    log.error("fetchCircles: bad response:${response.status}, ${response.data}")
                    state.message = "fetchCircles: bad response:${response.status}, ${response.data}"
                }
        }
    } catch (e) {
        handleException("fetch circles", e)
    }
}

def fetchPlaces() {
    if (isEmpty(circle)) {
        log.warn("fetchPlaces: circle not set")
        return;
    }

    def params = life360Params("/circles/${circle}/places")
    if (getLogRawPayload()) log.trace("fetchPlaces: GET ${params.uri}")
    try {
        httpGet(params) {
            response ->
                captureCookies(response)
                if (getLogRawPayload()) log.trace("fetchPlaces: ${response.status} ${response.data}")
                if (response.status == 200) {
                    state.places = response.data.places?.collect { [id: it.id, name: it.name, latitude: it.latitude, longitude: it.longitude, radius: it.radius] }
                    forceNextDeviceUpdate()
                    if (!state.places) log.warn("fetchPlaces: 0 places returned \u2014 check that your Life360 circle has at least one place")
                    if (logEnable) log.debug("fetchPlaces: ${state.places?.size() ?: 0} places: ${state.places?.collect { showNamesInLogs() ? it.name : it.id }}")
                    state.message = null
                    state.placesEmptyWarned = false  // reset rising-edge flag now that places are loaded
                } else if (response.status == 401 || response.status == 403) {
                    log.error("fetchPlaces: AUTH (${response.status}) \u2014 token may be expired or revoked")
                    state.message = "fetchPlaces: AUTH error (${response.status}) \u2014 re-paste access token"
                } else {
                    log.error("fetchPlaces: bad response:${response.status}, ${response.data}")
                    state.message = "fetchPlaces: bad response:${response.status}, ${response.data}"
                }
        }
    } catch (e) {
        handleException("fetch places", e)
    }
}

def fetchMembers(boolean periodic = false) {
    if (isEmpty(circle)) {
        log.warn("fetchMembers: circle not set")
        return;
    }
    def params = life360Params("/circles/${circle}/members")
    def cookies = state["cookies"]
    if (cookies) params["headers"]["Cookie"] = cookies
    if (getLogRawPayload()) log.trace("fetchMembers: GET ${params.uri}")
    asynchttpGet("handleMembersResponse", params, [periodic: periodic])
}

def handleMembersResponse(response, data) { withTiming("Roster response") { onMembersResponse(response, data) } }

private onMembersResponse(response, data) {
    boolean periodic = (data?.periodic == true)   // routine refreshes only log: they must not touch state.message (location-path banners live there)
    Integer status = response.status
    if (!status) {
        String errMsg = response.getErrorMessage() ?: "(no details)"
        if (periodic) log.warn("fetchMembers: network error: ${errMsg}") else log.error("fetchMembers: network error: ${errMsg}")
        if (!periodic) state.message = "fetchMembers: network error: ${errMsg}"
        return
    }

    captureCookiesAsync(response)

    if (getLogRawPayload()) { try { log.trace("fetchMembers: ${status} ${response.json}") } catch (ignored) {} }

    if (status == 200) {
        def rawMembers
        try {
            rawMembers = response.json?.members
        } catch (e) {
            log.error("fetchMembers: failed to parse response JSON: ${e.message}")
            if (!periodic) state.message = "fetchMembers: invalid response body (parse error)"
            return
        }
        if (rawMembers == null || (rawMembers.isEmpty() && !isEmpty(state.members))) {   // 200 without a roster: keep what we have rather than wiping state.members
            log.warn("fetchMembers: 200 response had no members list; keeping the existing roster")
            if (!periodic) state.message = "fetchMembers: response had no members list"
            return
        }
        // store only the fields the app needs (id/firstName/lastName/issues) — the full
        // member object carries location, avatar, communications, etc. and is large; trimming
        // here keeps state small so every execution's deserialize cost stays low
        def newMembers = rawMembers?.sort(false) { it.id }?.collect { [id: it.id, firstName: it.firstName ?: "", lastName: it.lastName ?: "", issues: [disconnected: it.issues?.disconnected ?: false]] }
        boolean rosterChanged = ((newMembers*.id ?: []) as Set) != ((state.members*.id ?: []) as Set)
        if (rosterChanged && !isEmpty(state.members)) log.info("fetchMembers: roster changed (${state.members.size()} -> ${newMembers?.size() ?: 0} members)")
        if (newMembers != state.members) state.members = newMembers   // also names / connected flag; skip the write when identical
        if (logEnable) log.debug("fetchMembers: ${state.members?.size() ?: 0} members: ${state.members?.collect { showNamesInLogs() ? it.firstName : it.id }}")
        if (!periodic && state.message != null) state.message = null
        if (periodic) {
            // routine refresh: sync devices only if who is in the circle changed
            logHeartbeat()
            if (rosterChanged) syncChildDevices()
            return
        }

        // sync child devices: create for newly selected members, remove devices for deselected ones.
        // This roster is for names and membership only; locations come solely from the per-member poll
        // (fetchMemberLocation), so the app and the driver never act on a second, possibly older, location.
        syncChildDevices()
    } else if (status == 401 || status == 403) {
        log.error("fetchMembers: access denied (${status}) \u2014 the token may be expired/revoked, or the circle may no longer be accessible; open Life360+ and re-paste the token (STEP 1) or re-select the circle (STEP 2)")
        if (!periodic) state.message = "fetchMembers: access denied (${status}) \u2014 open Life360+ and re-paste the access token (STEP 1), or re-select the circle (STEP 2) if it was deleted or you left it"
    } else if (status == 404) {
        log.error("fetchMembers: circle not found (404) \u2014 all location updates will fail until you open Life360+ and re-select the circle (STEP 2)")
        if (!periodic) state.message = "fetchMembers: circle not found \u2014 open Life360+ and re-select the circle (STEP 2)"
    } else {
        if (periodic) log.warn("fetchMembers: bad response:${status}") else log.error("fetchMembers: bad response:${status}")
        if (!periodic) state.message = "fetchMembers: bad response:${status}"
    }
}

/**
 * fetch location for every selected member
 */
boolean fetchLocations(boolean routine = false) {
    if (isEmpty(circle)) {
        if (logEnable) log.debug("fetchLocations: circle not set")
        return false
    } else if (isEmpty(settings.users)) {
        if (logEnable) log.debug("fetchLocations: no users selected")
        return false
    }

    long currentTimeMs = new Date().getTime()

    // honor a server-driven rate-limit window from a prior 429
    if (state.rateLimitedUntilMs && currentTimeMs < state.rateLimitedUntilMs) {
        if (logEnable) log.debug("fetchLocations: rate-limited for ${(state.rateLimitedUntilMs - currentTimeMs)/1000}s, skipping")
        return false
    }
    // if the token is known-bad, stop hammering until the user pastes a new one
    if (state.tokenLikelyExpired) {
        if (logEnable) log.debug("fetchLocations: token flagged expired; skipping until refreshed")
        return false
    }

    def ctx = buildPollContext()   // shared across all member fetches this tick

    settings.users.each { memberId ->
        // a slow tick skips a member the fast timer polled a moment ago; if it stops, the next slow tick polls them again
        if (routine) {
            long agoMs = currentTimeMs - (rtGet("lastFetch-${memberId}") ?: 0L)
            if (agoMs < dynamicPollFreqSecs() * 2000L) {
                if (logEnable) log.debug("fetchLocations: member:${memberDisplayName(memberId)}: fast timer polled ${(long)(agoMs / 1000L)}s ago, skipping slow-tick poll")
                return
            }
        }
        fetchMemberLocation(memberId, ctx)
    }

    return true
}

def fetchMemberLocation(memberId, Map ctx = null) {
    long startMs = new Date().getTime()
    // honor a server-driven rate-limit window (429) here too: the fast timer calls this directly and would
    // otherwise keep requesting, and keep extending the window, while Life360 is already refusing us
    if (state.rateLimitedUntilMs && startMs < state.rateLimitedUntilMs) {
        if (logEnable) log.debug("fetchMemberLocation: member:${memberDisplayName(memberId)}: rate-limited for ${(long)((state.rateLimitedUntilMs - startMs) / 1000L)}s, skipping")
        return
    }
    int effectiveSecs = (settings.dynamicPolling && isMemberInTransit(memberId))
        ? dynamicPollFreqSecs()
        : pollFreqSecs()
    Integer httpTimeout = clamp(effectiveSecs, 5, DEFAULT_POLL_SECS)   // a hung request times out within this member's own poll interval
    // transient-error backoff: skip if still in backoff window after a prior 5xx
    long transientUntilMs = (state["transientUntilMs-${memberId}"] ?: 0L) as long
    if (transientUntilMs > 0 && startMs < transientUntilMs) {
        if (logEnable) {
            long remainSecs = (long)((transientUntilMs - startMs) / 1000L)
            log.debug("fetchMemberLocation: member:${memberDisplayName(memberId)}: transient backoff ${remainSecs}s remaining, skipping")
        }
        return
    }

    def params = life360Params("/circles/${circle}/members/${memberId}")
    params.timeout = httpTimeout

    def cookies = ctx?.cookies ?: state["cookies"]
    if (cookies) params["headers"]["Cookie"] = cookies

    def tag = state["etag-${memberId}"]
    if (tag) params["headers"]["If-None-Match"] = tag

    asynchttpGet("handleMemberLocationResponse", params, [memberId: memberId, ctx: ctx, etagSent: tag, sentMs: startMs])
}

Long rtGet(String name) { return RUNTIME[rtKey(name)] as Long }

void rtSet(String name, Long value) {
    if (value == null) RUNTIME.remove(rtKey(name)) else RUNTIME[rtKey(name)] = value
}

String rtKey(String name) { return "${app.id}-${name}".toString() }

def handleMemberLocationResponse(response, Map data) { withTiming("Location response") { onLocationResponse(response, data) } }

private onLocationResponse(response, Map data) {
    long tReply = new Date().getTime()
    if (data?.sentMs) timed("Life360 wait (not hub time)", data.sentMs as long)
    String memberId = data.memberId
    Map ctx = data.ctx

    String memberName = memberDisplayName(memberId)

    // AsyncResponse.hasError() returns true for ANY non-2xx, including 304.
    // Use response.status as the primary gate; null/zero means a network-level failure.
    Integer status = response.status
    if (!status) {
        long delaySecs = applyTransientBackoff(memberId)
        int count = state["transientCount-${memberId}"] as int
        log.warn("fetchMemberLocation: NETWORK ERROR x${count} for member:${memberName}: ${response.getErrorMessage() ?: "(no details)"}; backing off ${delaySecs}s")
        return
    }

    captureCookiesAsync(response)

    if (status == 200) {
        // Life360 no longer answers If-None-Match with a 304: it returns a full 200 carrying the same etag. An unchanged etag
        // means no new fix, so skip the JSON parse and the driver call. A member Life360 still calls in transit whose etag has
        // not changed for STALE_ETAG_SECS gets one driver call carrying staleSecs only with Early Parked Detection on for that member; the driver then shows inTransit false.
        def eTag = response.headers?.find { it.key?.equalsIgnoreCase("l360-etag") }?.value
        def prevTag = state["etag-${memberId}"]
        boolean unchanged = (eTag && (eTag == data.etagSent || eTag == prevTag))   // sent tag too: an older response arriving after a newer one must not roll the etag back
        Long forcedAt = rtGet("forceUpdate-${memberId}")
        boolean forced = forcedAt != null && ((data.sentMs ?: 0L) as long) >= forcedAt   // only a request sent after the force
        long nowMs = new Date().getTime()
        if (!eTag && nowMs - (rtGet("noEtagWarnMs") ?: 0L) > MEMBERS_REFRESH_SECS * 1000L) {   // at most one warning per roster-refresh interval, for the whole app
            rtSet("noEtagWarnMs", nowMs)
            log.warn("fetchMemberLocation: Life360 sent no l360-etag header (member:${memberName}); skipping unchanged polls and the stopped-phone check are off until it returns")
        }
        String changedKey = "etagChangedMs-${memberId}"
        Long changedAt = rtGet(changedKey)
        if (!unchanged || changedAt == null) { changedAt = nowMs; rtSet(changedKey, nowMs) }
        if (unchanged && !forced) {
            boolean moving = isMemberInTransit(memberId)
            long staleSecs = (long)((nowMs - changedAt) / 1000L)
            if (moving && staleSecs >= STALE_ETAG_SECS) rtSet(changedKey, nowMs)   // one Early Parked Detection check per window
            if (!moving || staleSecs < STALE_ETAG_SECS || !parkedClampOn(memberId)) {
                if (logEnable) log.debug("fetchMemberLocation: SUCCESS (200, etag unchanged -> treated as 304), member:${memberName}")
                if (state.watchdogWarned) log.info("WATCHDOG: cleared \u2014 Life360 fetch succeeded again (unchanged)")
                markFetchSuccess(memberId)
                timed("Reply: unchanged", tReply)
                return
            }
            ctx = (ctx ?: [:]) + [staleSecs: staleSecs]   // copy: ctx is shared by every member this tick
        }
        def memberObj
        try {
            memberObj = response.json
        } catch (e) {
            log.error("fetchMemberLocation: JSON parse error for member:${memberName} (HTML body on 200?): ${e.message}")
            return
        }
        if (logEnable) log.debug("fetchMemberLocation: SUCCESS (200), locationUpdate:true, member:${memberName}")
        String locTsKey = "locTs-${memberId}"
        String rawTs = memberObj?.location?.timestamp?.toString()
        Long locTs = rawTs?.isLong() ? rawTs.toLong() : null
        if (logEnable && !unchanged && prevTag && locTs != null && locTs == rtGet(locTsKey)) log.debug("fetchMemberLocation: FALSE POSITIVE: etag changed but location timestamp did not (${locTs}), etag:${eTag?.take(6)} sent:${data.etagSent?.take(6)} stored:${prevTag?.take(6)}, member:${memberName}")
        if (locTs != null) rtSet(locTsKey, locTs)
        if (ctx?.logRawPayload ?: getLogRawPayload()) log.trace("fetchMemberLocation: 200 member:${memberName} ${memberObj}")
        String hubMode = location.mode?.toString()   // before the device update: its presence change can switch the mode
        notifyChildDevice(memberId, memberObj, ctx)
        try {
            withTiming("Place alerts") { checkPlaceAlerts(memberId, memberObj, hubMode) }
        } catch (e) {
            log.error("checkPlaceAlerts: member:${memberName}: ${e}")
        }
        if (forced) rtSet("forceUpdate-${memberId}", null)
        timed("Reply: changed", tReply)
        if (state.watchdogWarned) log.info("WATCHDOG: cleared \u2014 Life360 fetch succeeded again")
        markFetchSuccess(memberId)
        if (eTag && !unchanged) state["etag-${memberId}"] = eTag

    } else if (status == 304) {
        if (state.watchdogWarned) log.info("WATCHDOG: cleared \u2014 Life360 fetch succeeded again (304)")
        markFetchSuccess(memberId)
        if (logEnable) log.debug("fetchMemberLocation: SUCCESS (304), prevInTransit:${isMemberInTransit(memberId)}, member:${memberName}")

    } else if (status == 401 || status == 403) {
        String jarBefore = cookieJarSummary()
        clearSessionCache()
        state.failCount = (state.failCount ?: 0) + 1
        log.error("fetchMemberLocation: AUTH (${status}); jar-at-failure [${jarBefore}]; cleared session; failCount=${state.failCount}")
        if (state.failCount >= AUTH_FAIL_THRESHOLD) {
            boolean wasExpired = state.tokenLikelyExpired ?: false
            state.tokenLikelyExpired = true
            state.message = "\u26a0 Access token appears expired/revoked (HTTP ${status} x${state.failCount}). Re-paste a fresh token from life360.com \u2192 DevTools \u2192 Network \u2192 token packet."
            // Rising edge only: re-arm the slow timer at the 5-min expired rate, THEN send the
            // one-shot device alert. notifyTokenExpired() must come after scheduleSlowTimer() —
            // the latter's unschedule() would otherwise cancel the reminder job notify arms.
            if (!wasExpired) { scheduleSlowTimer(); notifyTokenExpired() }
        } else {
            state.message = "AUTH ERROR (${status}) on fetchMemberLocation member:${memberName}; cleared session, will retry"
        }

    } else if (status == 429) {
        Integer retryAfter = null
        try { retryAfter = response.headers?.find { it.key?.equalsIgnoreCase("Retry-After") }?.value?.toInteger() } catch (ignored) {}
        Integer delaySecs = Math.min(retryAfter ?: RATE_LIMIT_FALLBACK_SECS, RATE_LIMIT_MAX_SECS) + RATE_LIMIT_BUFFER_SECS
        state.rateLimitedUntilMs = Math.max((state.rateLimitedUntilMs ?: 0L) as long, new Date().getTime() + (delaySecs * 1000L))
        log.warn("fetchMemberLocation: RATE_LIMIT (429); backing off ${delaySecs}s")
        state.message = "Rate limited (429) \u2014 backing off ${delaySecs}s, will retry automatically"

    } else if (isTransientStatus(status)) {
        long delaySecs = applyTransientBackoff(memberId)
        int count = state["transientCount-${memberId}"] as int
        log.warn("fetchMemberLocation: TRANSIENT (${status}) x${count} for member:${memberName}; backing off ${delaySecs}s")
        state.message = "Transient error (${status}) x${count} for member:${memberName} \u2014 backing off ${delaySecs}s, will retry automatically"

    } else {
        log.error("fetchMemberLocation: unexpected response:${status} for member:${memberName}")
        state.message = "ERROR: fetchMemberLocation: ${status} for member:${memberName}"
    }
}

private static int clamp(int val, int lo, int hi) {
    return Math.min(Math.max(val, lo), hi)
}

/**
 * True if the status is a server-side failure worth retrying with backoff rather than surfacing
 * as an actionable error. Deliberately a range, not an allow-list: an allow-list has to be
 * extended every time Life360 or Cloudflare returns a code nobody anticipated, and until it is,
 * that code falls through to the generic error path with no backoff at all.
 */
private static boolean isTransientStatus(Integer status) {
    if (status == null) return false
    if (status in TRANSIENT_4XX) return true
    return status >= 500 && !(status in PERMANENT_5XX)
}

private long applyTransientBackoff(String memberId) {
    int count = ((state["transientCount-${memberId}"] ?: 0) as int) + 1
    state["transientCount-${memberId}"] = count
    int pollSecs = pollFreqSecs()
    int shift = Math.min(count - 1, MAX_BACKOFF_SHIFT)
    long delaySecs = Math.min((long)(pollSecs * (1L << shift)), (long)TOKEN_EXPIRED_POLL_SECS)
    state["transientUntilMs-${memberId}"] = new Date().getTime() + (delaySecs * 1000L)
    return delaySecs
}

private void markFetchSuccess(String memberId) {
    // every write below is skipped when it would change nothing — steady state writes no state at all
    if (state.failCount) state.failCount = 0
    if (state.tokenLikelyExpired) state.tokenLikelyExpired = false
    if (state.rateLimitedUntilMs != null) state.rateLimitedUntilMs = null
    if (state.message != null) state.message = null
    long nowMs = new Date().getTime()
    // watchdog threshold is >= 10 min, so 1-minute resolution is plenty and keeps this to about one state write a minute
    if (!state.lastSuccessMs || nowMs - (state.lastSuccessMs as long) >= 60000L) state.lastSuccessMs = nowMs
    if (state["transientCount-${memberId}"]) state["transientCount-${memberId}"] = 0
    if (state["transientUntilMs-${memberId}"] != null) state.remove("transientUntilMs-${memberId}")
    if (state.watchdogWarned) {
        state.watchdogWarned = false
    }
}

/**
 * Classify an exception thrown by httpGet/httpPost into one of:
 *   "TIMEOUT" | "AUTH" | "RATE_LIMIT" | "TRANSIENT" | "OTHER"
 * Updates state (failCount, tokenLikelyExpired, rateLimitedUntilMs, cookies) so the
 * next scheduled poll can react. Returns the classification string.
 */
String handleException(String tag, Exception e) {
    Integer status = null
    try { status = e.response?.status } catch (ignored) { /* not all exceptions carry .response */ }

    if (e instanceof HttpTimeoutException || e instanceof SocketTimeoutException) {
        log.error("${tag}: TIMEOUT: ${e}")
        state.message = "TIMEOUT: ${tag}"
        return "TIMEOUT"
    }
    if (status == 401 || status == 403) {
        // ha-life360 treats 403 the same as 401: clear session, back off, surface to user.
        String jarBefore = cookieJarSummary()
        clearSessionCache()
        state.failCount = (state.failCount ?: 0) + 1
        log.error("${tag}: AUTH (${status}); jar-at-failure [${jarBefore}]; cleared session; failCount=${state.failCount}")
        if (state.failCount >= AUTH_FAIL_THRESHOLD) {
            boolean wasExpired = state.tokenLikelyExpired ?: false
            state.tokenLikelyExpired = true
            state.message = "\u26a0 Access token appears expired/revoked (HTTP ${status} x${state.failCount}). Re-paste a fresh token from life360.com \u2192 DevTools \u2192 Network \u2192 token packet."
            // Rising edge only: re-arm the slow timer at the 5-min expired rate, THEN send the
            // one-shot device alert. notifyTokenExpired() must come after scheduleSlowTimer() —
            // the latter's unschedule() would otherwise cancel the reminder job notify arms.
            if (!wasExpired) { scheduleSlowTimer(); notifyTokenExpired() }
        } else {
            state.message = "AUTH ERROR (${status}) on ${tag}; cleared session, will retry"
        }
        return "AUTH"
    }
    if (status == 429) {
        Integer retryAfter = readRetryAfterSecs(e)
        Integer delaySecs = Math.min(retryAfter ?: RATE_LIMIT_FALLBACK_SECS, RATE_LIMIT_MAX_SECS) + RATE_LIMIT_BUFFER_SECS
        state.rateLimitedUntilMs = Math.max((state.rateLimitedUntilMs ?: 0L) as long, new Date().getTime() + (delaySecs * 1000L))
        log.warn("${tag}: RATE_LIMIT (429); backing off ${delaySecs}s")
        state.message = "Rate limited (429) \u2014 backing off ${delaySecs}s, will retry automatically"
        return "RATE_LIMIT"
    }
    if (isTransientStatus(status)) {
        log.warn("${tag}: TRANSIENT (${status}); will retry next tick")
        state.message = "Transient error (${status}) \u2014 will retry automatically"
        return "TRANSIENT"
    }
    def err = null
    try { err = e.response?.data } catch (ignored) {}
    log.error("handleException: ${tag}: ${status}: ${err}: ${e}")
    state.message = "ERROR: ${tag}: ${status}, ${err}"
    return "OTHER"
}

private void notifyTokenExpired() {
    if (isEmpty(settings.notifyDevices)) return
    if (settings.notifyTokenExpiry == false) return
    String msg = "Life360 token expired \u2014 re-paste a fresh access token"
    settings.notifyDevices.each { dev ->
        try {
            dev.deviceNotification(msg)
        } catch (e) {
            log.error("notifyTokenExpired: ${dev?.displayName}: ${e}")
        }
    }
    scheduleTokenExpiryReminder()
}

private void scheduleTokenExpiryReminder() {
    unschedule("sendTokenExpiryReminder")
    String freq = settings.notifyRepeatHours ?: "never"
    if (freq == "never") return
    int delaySecs = freq.toInteger() * SECS_PER_HOUR
    runIn(delaySecs, "sendTokenExpiryReminder")
    if (logEnable) log.debug("scheduleTokenExpiryReminder: next reminder in ${freq}h")
}

def sendTokenExpiryReminder() {
    if (!state.tokenLikelyExpired) return          // token refreshed, stop chain
    if (settings.notifyTokenExpiry == false) return // master toggle off
    if (isEmpty(settings.notifyDevices)) return
    String msg = "Life360 token still expired \u2014 re-paste a fresh access token"
    settings.notifyDevices.each { dev ->
        try {
            dev.deviceNotification(msg)
        } catch (e) {
            log.error("sendTokenExpiryReminder: ${dev?.displayName}: ${e}")
        }
    }
    log.warn("sendTokenExpiryReminder: token still expired, reminder sent")
    scheduleTokenExpiryReminder()  // schedule the next repeat
}

private Integer readRetryAfterSecs(Exception e) {
    try {
        def h = e.response?.getFirstHeader('Retry-After')
        if (h?.value != null) {
            return Integer.parseInt(h.value.toString().trim())
        }
    } catch (ignored) {}
    return null
}

private Map life360Params(String path, int version = 3) {
    String base = (version == 6) ? LIFE360_BASE_URL_V6 : (version == 4) ? LIFE360_BASE_URL_V4 : LIFE360_BASE_URL_V3
    return [
        uri    : "${base}${path}",
        headers: getHttpHeaders(),
        timeout: HTTP_TIMEOUT_SECS
    ]
}

Map getHttpHeaders() {
    // try to match these headers:
    // - https://github.com/pnbruckner/life360/blob/master/life360/const.py#L7
    // - https://github.com/pnbruckner/life360/blob/master/life360/api.py#L46
    def baseHeaders = [
        "Accept"       : "application/json",
        "cache-control": "no-cache",
        // alternate Life360 mobile-app fingerprint to try (also requires X-Application header below):
        // "User-Agent"   : "com.life360.android.safetymapd/KNSTNB/24.50.0 android/14",
        // "X-Application": "com.life360.android.safetymapd",
        "User-Agent"   : "com.life360.android.safetymapd/KOKO/23.50.0 android/13",
    ]

    // part of newer API
    //    if (!isEmpty(circle)) {
    //        baseHeaders["circleid"] = circle
    //    }

    if (!isEmpty(access_token)) {
        baseHeaders["Authorization"] = "Bearer " + access_token
    }
    return baseHeaders
}

// ----------------------------------------------------------------------------
// Utility functions
// ----------------------------------------------------------------------------
/**
 * Section header bar. Hubitat puts the header in a full-width cell with an 8px side margin, while
 * half-width inputs (width: 6) get none, so they start 8px further left than the header.
 * The negative margin pulls the header out to the card's edge, and the style rule gives half-width
 * and third-width cells the same 8px margin, so every input sits indented under its header.
 */
static String header(text) {
    return "<style>.form .mdl-grid > .mdl-cell--6-col,.form .mdl-grid > .mdl-cell--4-col{margin-left:8px !important}</style>" +
        "<div style='margin:0 -16px;color:#ffffff;font-weight: bold;background-color:#8652ff;padding-top: 10px;padding-bottom: 10px;border: 1px solid #000000;box-shadow: 2px 3px #8B8F8F;border-radius: 10px'><image style='padding: 0px 10px 0px 10px;' src=https://raw.githubusercontent.com/jpage4500/hubitat-drivers/master/life360/images/logo-white.png width='50'> ${text}</div>"
}

static boolean isEmpty(text) {
    return text == null || text.isEmpty()
}

/**
 * Both privacy toggles default ON ("include in logs"). On a fresh install
 * settings.* is null until the user opens the app and hits Done — treat null
 * as the documented default so behavior matches the UI.
 */
boolean showNamesInLogs() {
    return settings.logShowNames != false
}

/**
 * called by child driver to honor the same toggle in its own logs
 */
boolean getShowNamesInLogs() {
    return showNamesInLogs()
}

/**
 * called by child driver to decide whether to include a Google Maps link in
 * its "moved" info log
 */
boolean getShowMapsLink() {
    return settings.logShowMapsLink != false
}

boolean getLogRawPayload() {
    return settings.logRawPayload == true
}

boolean getLogDrivingTransitions() {
    return settings.logDrivingTransitions != false
}

private String memberDisplayName(String memberId) {
    if (!showNamesInLogs()) return memberId
    return state.members?.find { it.id == memberId }?.firstName ?: memberId
}

// -------------------------------------------------------------------

/**
 * called when user hits DONE on app for the first time
 */
def installed() {
    log.info("installed")
    syncChildDevices()
    subscribe(location, 'systemStart', initialize)
    refreshUserSettings()           // learn the account's units preference (settings.unitOfMeasure)
    scheduleSlowTimer()
}

/**
 * called when user hits DONE on app (already installed)
 */
def updated() {
    log.info("updated: pollFreq:${settings.pollFreq}, dynamicPolling:${settings.dynamicPolling}, dynamicPollFreq:${settings.dynamicPollFreq}, logEnable:${logEnable}, logRawPayload:${settings.logRawPayload}, notifyTokenExpiry:${settings.notifyTokenExpiry}, notifyRepeatHours:${settings.notifyRepeatHours}")
    // user clicked Done — assume any pasted token is fresh; let polling resume
    state.tokenLikelyExpired = false
    state.failCount = 0
    state.rateLimitedUntilMs = null   // Done clears a rate-limit pause
    state.message = null
    unschedule("sendTokenExpiryReminder")  // clear any pending repeat reminder
    state.tokenStatus = null        // clear so a freshly-pasted token doesn't show stale status
    resetWatchdog()                 // re-arm the WATCHDOG warning and clear its banner
    forceNextDeviceUpdate()
    if (!isEmpty(circle) && !isEmpty(access_token)) {   // Done = refresh the roster now, don't wait out the floor
        rtSet("lastMembersPollMs", new Date().getTime())
        fetchMembers()
    }
    removeObsoleteStateKeys()
    if (!settings.placeAlertsEnabled) clearPlaceAlertState()
    syncChildDevices()
    refreshUserSettings()           // refresh the account's units preference (settings.unitOfMeasure)
    scheduleSlowTimer()
}

def initialize(evt) {
    log.info("initialize: ${evt.device} ${evt.value} ${evt.name}")
    clearSessionCache()             // drop session caches (cookies, backoff) left over from before the restart
    removeObsoleteStateKeys()
    rtSet("lastMembersPollMs", null)  // refresh the roster on the first tick after reboot
    resetWatchdog()                   // re-arm the WATCHDOG warning and clear its banner
    syncChildDevices()
    refreshUserSettings()
    scheduleSlowTimer()
}

private void removeObsoleteStateKeys() {
    ["placesJson", "cachedHome", "scheduledBaseSecs", "pollIntervalSecs",
     "dynamicPollingActive", "memberInTransit", "lastCirclesFetchMs", "lastCirclesPollMs", "memberCount", "placeLeavePending",
     "placeAlertTestStatus", "placeAlertTestStatusPending"].each { state.remove(it) }
    removeStateKeysWithPrefix(["inflight-", "fastChain-"])  // in-flight and per-member fast-chain markers from earlier versions
    List<String> obsoleteAttributes = ["isMoving"]   // device attributes removed in later versions
    getChildDevices()?.each { dev ->
        try { dev.removeObsoleteAttributes(obsoleteAttributes) } catch (e) { log.warn("removeObsoleteStateKeys: ${dev.displayName} could not clear old attributes: ${e}") }
    }
}


def uninstalled() {
    log.info("uninstalled")
    RUNTIME.keySet().findAll { it.startsWith("${app.id}-") }.each { RUNTIME.remove(it) }
    clearTiming()
    removeChildDevices(getChildDevices())
}

/**
 * called by a child device's Refresh (and its preference save): fetch now and update every device
 */
def refresh() {
    forceNextDeviceUpdate()
    fetchLocations()
}

/**
 * Arm the SLOW timer — the steady-state poll that fetches every selected member, refreshes
 * the roster/heartbeat, and runs the watchdog. Fires at the user's Default Refresh Rate
 * (settings.pollFreq), or every 5 min while the token is flagged expired (probe-only).
 * Members in motion are additionally polled by one shared fast timer (see ensureFastTimer).
 */
def scheduleSlowTimer() {
    // Full clean rebuild: no-arg unschedule() clears every job, including the fast timer; the next slow tick restarts it for movers.
    unschedule()
    rtSet("fastTimerOn", null)

    // Re-arm the repeat reminder JOB if the token is flagged expired — unschedule() above killed
    // it. Only re-arms the timer; it does NOT re-send device alerts, so a reboot/refresh while
    // expired stays silent. The one-shot alert is fired by the auth-failure rising edge instead.
    if (state.tokenLikelyExpired) scheduleTokenExpiryReminder()
    schedulePlaceFlush()   // re-arm held Place Alerts, also killed by unschedule()

    int baseSecs = state.tokenLikelyExpired ? TOKEN_EXPIRED_POLL_SECS : pollFreqSecs()

    // pollFreq=0 means Disabled — leave polling off
    if (baseSecs <= 0) {
        log.info("scheduleSlowTimer: polling DISABLED (pollFreq=0)")
        return
    }

    log.info("scheduleSlowTimer: baseSecs:${baseSecs}, pollFreq:${settings.pollFreq}, dynamicPolling:${settings.dynamicPolling}, dynamicPollFreq:${settings.dynamicPollFreq}")

    schedule(cronForSecs(baseSecs), handleSlowTimer)
}

// runs c and adds its time to the Timing Stats under name
private withTiming(String name, Closure c) {
    long t0 = new Date().getTime()
    try { return c() } finally { timed(name, t0) }
}

// approximate: two runs finishing at the same instant can drop one count
private void timed(String name, long startMs) {
    if (settings.timingStats != true) return
    long ms = new Date().getTime() - startMs
    String key = rtKey(name)
    TIMING[key] = mergeTiming(TIMING[key] as List, [1L, ms, ms])
    if (rtGet("timingSinceMs") == null) {   // first sample of a new window: drop driver rows left by in-flight replies
        clearDriverTiming()
        rtSet("timingSinceMs", new Date().getTime())
    }
}

// [runs, totalMs, maxMs] + [runs, totalMs, maxMs]
private static List mergeTiming(List a, List b) {
    if (a == null) return b
    return [(a[0] as long) + (b[0] as long), (a[1] as long) + (b[1] as long), Math.max(a[2] as long, b[2] as long)]
}

private void clearDriverTiming() {
    getChildDevices()?.each { dev -> try { dev.clearTimingStats() } catch (ignored) {} }
}

private void clearTiming() {
    TIMING.keySet().findAll { it.startsWith(rtKey("")) }.each { TIMING.remove(it) }
    rtSet("timingSinceMs", null)
    clearDriverTiming()
}

private String timingTable() {
    String prefix = rtKey("")
    Map agg = [:]
    TIMING.findAll { k, v -> k.startsWith(prefix) }.each { k, v -> agg[k.substring(prefix.length())] = v }
    getChildDevices()?.each { dev ->   // driver rows, summed over every member device
        try { dev.timingSnapshot()?.each { n, v -> agg[n] = mergeTiming(agg[n] as List, v as List) } } catch (ignored) {}
    }
    def rows = agg.collect { n, v -> [name: n, runs: v[0] as long, total: v[1] as long, max: v[2] as long] }
        .sort { a, b -> (a.name.startsWith("Life360 wait") <=> b.name.startsWith("Life360 wait")) ?: (b.total <=> a.total) }
    if (!rows) return "<small style='color:#666'>No timings yet: they appear after the next poll.</small>"
    Long since = rtGet("timingSinceMs")
    String html = "<small style='color:#666'>Since ${since ? new Date(since).format('MMM d HH:mm', location.timeZone) : '?'}. Reply rows and Device update run inside Location response; Driver rows run inside Device update.</small><table style='font-size:12px'><tr><th align=left>Function</th><th>Runs</th><th>Total s</th><th>Avg ms</th><th>Max ms</th></tr>"
    rows.each { html += "<tr><td>${it.name}</td><td align=right>${it.runs}</td><td align=right>${sprintf('%.1f', it.total / 1000.0)}</td><td align=right>${it.runs ? (long)(it.total / it.runs) : 0}</td><td align=right>${it.max}</td></tr>" }
    return html + "</table>"
}

// poll-rate accessors — single source of truth for the UI defaults so the fallback can't drift
private int pollFreqSecs()        { return (settings.pollFreq ?: "60").toInteger() }
private int dynamicPollFreqSecs() { return (settings.dynamicPollFreq ?: "20").toInteger() }

// next poll of each member reaches its device even if unchanged
private void forceNextDeviceUpdate() {
    long nowMs = new Date().getTime()
    settings.users?.each { rtSet("forceUpdate-${it}", nowMs) }
}

// Early Parked Detection for a member, decided by the device (its override, else this app's setting)
private boolean parkedClampOn(memberId) {
    try { return getChildDevice("${app.id}.${memberId}")?.earlyParkedOn([parkedClamp: settings.parkedClamp == true]) == true }
    catch (e) { log.warn("parkedClampOn: could not ask the device about Early Parked Detection: ${e}"); return false }
}

/**
 * Whether the fast timer should run at all: dynamic polling enabled, the dynamic rate actually
 * faster than the default rate, and the token healthy. The fast tick picks who is in transit.
 */
private boolean fastPollEligible() {
    int dyn = dynamicPollFreqSecs()
    return (settings.dynamicPolling && dyn > 0 && pollFreqSecs() > dyn && !state.tokenLikelyExpired)
}

// starts the one recurring fast job if it isn't armed; it polls every member in transit
private void ensureFastTimer() {
    if (rtGet("fastTimerOn") != null || !fastPollEligible()) return
    int dyn = dynamicPollFreqSecs()
    if (logEnable) log.debug("ensureFastTimer: fast polling every ${dyn}s")
    unschedule("handleFastTimer")
    schedule(cronForSecs(dyn), handleFastTimer)
    rtSet("fastTimerOn", 1L)
}

private void stopFastTimer(String why) {
    unschedule("handleFastTimer")
    rtSet("fastTimerOn", null)
    if (logEnable) log.debug("fastTick: ${why}, fast polling stopped")
}

def handleFastTimer() { withTiming("Fast tick") { fastTick() } }

private fastTick() {
    if (!fastPollEligible()) { stopFastTimer("fast polling not eligible"); return }
    List movers = settings.users?.findAll { isMemberInTransit(it) }
    if (!movers) {
        stopFastTimer("nobody in transit")
        return
    }
    long nowMs = new Date().getTime()
    if (state.rateLimitedUntilMs && nowMs < state.rateLimitedUntilMs) return   // 429 window: keep ticking, send nothing
    def ctx = buildPollContext()
    movers.each { memberId ->
        rtSet("lastFetch-${memberId}", nowMs)   // only fast polls count for the slow-tick skip
        fetchMemberLocation(memberId, ctx)
    }
}

// a runIn left pending by a version with per-member chains
def fastPollMember(data) { if (isMemberInTransit(data?.memberId?.toString())) ensureFastTimer() }

private void resetWatchdog() {
    if (state.watchdogWarned) state.watchdogWarned = false   // re-arm the rising-edge warning
    rtSet("watchdogResetMs", new Date().getTime())   // the watchdog measures from here or the last success, whichever is later
    if (state.message?.startsWith("WATCHDOG")) state.message = null   // the next tick re-checks and re-warns if still failing
}

/**
 * SLOW timer callback — watchdog + roster/heartbeat refresh + full member poll.
 */
def handleSlowTimer() { withTiming("Slow tick") { slowTick() } }

private slowTick() {
    // watchdog: if we haven't had a successful fetch in a long time, surface it loudly.
    // Threshold = max(pollFreq * 10, 10 minutes). state.message is rendered on mainPage and setupPage,
    // and a log.warn shows up in Hubitat's main log so the user can see something is wrong
    // without needing to rely on the auto_reboot script.
    Long now = new Date().getTime()
    Long lastSuccess = state.lastSuccessMs as Long
    Long resetMs = rtGet("watchdogResetMs")
    if (resetMs != null && (lastSuccess == null || resetMs > lastSuccess)) lastSuccess = resetMs
    if (lastSuccess != null && !isEmpty(circle) && !isEmpty(settings.users)) {   // nothing to poll means nothing to watch
        long ageMs = now - lastSuccess
        int pollFreqSec = pollFreqSecs()
        long thresholdMs = Math.max((long)(pollFreqSec * 10L * 1000L), (long)(10L * 60L * 1000L))
        if (ageMs > thresholdMs && !state.tokenLikelyExpired) {
            // only log on the rising edge — otherwise this would spam every poll tick
            if (!state.watchdogWarned) {
                long ageMin = (long)(ageMs / 60000L)
                log.warn("WATCHDOG: no successful Life360 update in ${ageMin} min")
                state.message = "WATCHDOG: no successful Life360 update in ${ageMin} min \u2014 token may be expired or Life360/Cloudflare is blocking; re-paste access token if needed."
                state.watchdogWarned = true
            }
        }
    }

    // roster refresh — membership + heartbeat. Rides the slow tick but floored at MEMBERS_REFRESH_SECS
    // (5 min while there is no roster yet, so a failed first fetch retries without spamming the log). Skipped while auth is bad or rate-limited.
    long lastMembersPollMs = rtGet("lastMembersPollMs") ?: 0L
    long membersIntervalMs = isEmpty(state.members) ? MEMBERS_RETRY_NO_ROSTER_SECS * 1000L : Math.max(pollFreqSecs(), MEMBERS_REFRESH_SECS) * 1000L
    boolean rateLimited = state.rateLimitedUntilMs && now < state.rateLimitedUntilMs
    if (!isEmpty(circle) && !isEmpty(access_token) && !state.tokenLikelyExpired && !rateLimited
            && now - lastMembersPollMs >= membersIntervalMs - 5000L) {   // slack: cron jitter must not cost a whole extra tick
        rtSet("lastMembersPollMs", now)
        fetchMembers(true)
        if (settings.placeAlertsEnabled) refreshPlacesInBackground()   // places added in Life360 show up for Place Alerts
    }

    // held Place Alerts are sent by flushPlaceAlerts; this catches any whose job was replaced by another member's reply
    sendHeldPlaceAlerts(now - PLACE_FLUSH_LATE_MS)

    // when the token is flagged expired, probe /users/me instead of fetching locations —
    // auto-recovers if the service healed (Cloudflare blip, transient outage, etc.)
    if (state.tokenLikelyExpired) {
        probeTokenAfterExpiry()
        return
    }

    if (settings.users?.any { isMemberInTransit(it) }) ensureFastTimer()   // the one re-arm point: after Done, a reboot or a failed fetch
    if (!fetchLocations(true)) return
}

/**
 * Async /users/me probe fired by handleSlowTimer when tokenLikelyExpired is set.
 * On 200: service is back — clear the flag and resume normal polling automatically.
 * On 401/403: token still dead — stay in degraded mode, reminders continue.
 * On network error or other status: stay quiet and try again next tick.
 */
private void probeTokenAfterExpiry() {
    if (isEmpty(access_token)) return
    def params = life360Params("/users/me")
    def cookies = state["cookies"]
    if (cookies) params["headers"]["Cookie"] = cookies
    asynchttpGet("handleTokenProbeResponse", params)
}

def handleTokenProbeResponse(response, data) {
    Integer status = response.status
    if (!status) {
        // network-level failure — stay quiet, try again next tick
        if (logEnable) log.debug("tokenProbe: network error \u2014 ${response.getErrorMessage() ?: "(no details)"}")
        return
    }
    captureCookiesAsync(response)
    if (getLogRawPayload()) { try { log.trace("tokenProbe: ${status} ${response.json}") } catch (ignored) {} }
    if (status == 200) {
        // service is back — auto-recover; clear state before the JSON parse so a garbled
        // 200 body doesn't leave the app stuck in slow-poll (a valid 200 means auth is OK)
        log.info("tokenProbe: 200 OK \u2014 token is valid; auto-recovering from expired state")
        resetWatchdog()   // re-arm the WATCHDOG warning and clear its banner
        state.tokenLikelyExpired = false
        state.failCount = 0
        state.rateLimitedUntilMs = null
        state.message = null
        unschedule("sendTokenExpiryReminder")
        scheduleSlowTimer()   // restore normal polling rate
        try {
            captureUnitOfMeasure(response.json)
        } catch (e) {
            log.warn("tokenProbe: could not parse units from response body: ${e.message}")
        }
    } else if (status == 401 || status == 403) {
        if (logEnable) log.debug("tokenProbe: ${status} \u2014 token still expired; waiting for user to re-paste")
    } else {
        log.warn("tokenProbe: unexpected status ${status} \u2014 will retry next tick")
    }
}

/**
 * Heartbeat line after a routine roster refresh, only if the logHeartbeat setting is on.
 */
private void logHeartbeat() {
    if (settings.logHeartbeat == false || isEmpty(state.members)) return   // null (never saved) = default on; nothing to report without a roster
    String circleName = showNamesInLogs() ? (state.circles?.find { it.id == settings.circle }?.name ?: settings.circle) : settings.circle
    log.info("heartbeat - ${circleName}: memberCount:${state.members?.size() ?: 0} ${memberStatusSummary()}")
}

/**
 * Per-member "name:connected/disconnected" summary for the heartbeat log, derived from each
 * member's issues.disconnected flag in state.members. Empty string if no members are selected.
 */
private String memberStatusSummary() {
    Map memberById = (state.members ?: []).collectEntries { [it.id, it] }
    return settings.users?.collect { memberId ->
        def member = memberById[memberId]
        boolean disconnected = (member?.issues?.disconnected?.toString() in ["1", "true"])
        " | ${memberDisplayName(memberId)}:${disconnected ? 'disconnected' : 'connected'}"
    }?.join(" ") ?: ""
}

/**
 * Create child devices for all selected members that don't already have one.
 * Returns the pre-existing device map (DNI -> device) it walked, so syncChildDevices()
 * can reuse it for orphan pruning instead of walking getChildDevices() a second time.
 */
def createChildDevices() {
    if (isEmpty(settings.users)) return null;
    if (isEmpty(state.members)) return null;

    // hoist getChildDevices() once — avoids O(N²) hub device-list walks
    Map childMap = getChildDevices().collectEntries { [it.deviceNetworkId, it] }

    settings.users.each { memberId ->
        String externalId = "${app.id}.${memberId}"
        if (!childMap.containsKey(externalId)) {
            def member = state.members.find { it.id == memberId }
            if (member == null) {
                log.warn("createChildDevices: member ${memberId} not found in state.members \u2014 skipping")
                return
            }
            def memberName = member.firstName ?: memberId
            log.info "createChildDevices: Creating Life360 Device: ${showNamesInLogs() ? memberName : memberId}"
            try {
                addChildDevice("jpage4500", "Life360+ Driver", externalId, null, ["name": "Life360 - ${memberName}", isComponent: false])
                state.remove("etag-${memberId}")   // new device: first poll must reach it
                log.info "createChildDevices: Child Device Successfully Created"
            }
            catch (e) {
                log.error "createChildDevices: Child device creation failed with error = ${e}"
            }
        }
    }
    return childMap
}

/**
 * Create child devices for new members and remove devices + all per-member state
 * for members that are no longer selected.
 */
def syncChildDevices() {
    if (isEmpty(settings.users)) return   // nothing to create or prune against

    // reuse the device map createChildDevices() already walked; any device it just added is a
    // wanted member so its absence from this pre-add snapshot can't misflag it as an orphan.
    Map childMap = createChildDevices() ?: getChildDevices().collectEntries { [it.deviceNetworkId, it] }
    Set<String> wantedDnis = settings.users.collect { "${app.id}.${it}".toString() } as Set
    childMap.each { dni, child ->
        if (!wantedDnis.contains(dni)) {
            log.info "syncChildDevices: removing orphan child: ${child.displayName} (${dni})"
            try {
                try { child.clearTimingStats() } catch (ignored) {}
                deleteChildDevice(dni)
                String memberId = dni.contains('.') ? dni.substring(dni.indexOf('.') + 1) : dni
                cleanupMemberState(memberId)
            } catch (e) {
                log.error "syncChildDevices: failed to remove ${child.displayName}: ${e}"
            }
        }
    }
}

/**
 * Remove ALL per-member state keys (session + identity) for a member that has been
 * deselected or removed. See MEMBER_STATE_PREFIXES_* for the canonical list.
 */
private void cleanupMemberState(String memberId) {
    (MEMBER_STATE_PREFIXES_SESSION + MEMBER_STATE_PREFIXES_IDENTITY).each { prefix ->
        state.remove("${prefix}${memberId}")
    }
    rtSet("etagChangedMs-${memberId}", null)
    rtSet("locTs-${memberId}", null)
    rtSet("lastFetch-${memberId}", null)
    rtSet("forceUpdate-${memberId}", null)
    rtSet("inTransit-${memberId}", null)
}

/**
 * Remove every state key whose name starts with one of the given prefixes, across all members.
 * Used when a class of per-member keys must be dropped wholesale (e.g. session keys after an
 * auth failure, or keys left by an older version).
 */
private void removeStateKeysWithPrefix(List<String> prefixes) {
    def toRemove = state.keySet().findAll { k ->
        String key = k?.toString()
        key && prefixes.any { key.startsWith(it) }
    }
    toRemove.each { state.remove(it) }
}

private removeChildDevices(delete) {
    delete.each { deleteChildDevice(it.deviceNetworkId) }
}

def notifyChildDevice(memberId, memberObj, Map ctx = null) {
    if (isEmpty(settings.users)) return;
    if (isEmpty(settings.place)) return;
    if (isEmpty(state.places)) {
        if (!state.placesEmptyWarned) {
            log.error("notifyChildDevice: state.places is empty \u2014 all location updates blocked; re-open app and press 'Fetch Places'")
            state.placesEmptyWarned = true
        }
        return
    }
    state.placesEmptyWarned = false

    // use pre-built context from fetchLocations() poll cycle, or build on the spot
    def home = ctx ? ctx.home : buildPlacesContext().home

    def externalId = "${app.id}.${memberId}"
    try {
        // find the appropriate child device based on app id and the device network id
        def deviceWrapper = getChildDevice("${externalId}")
        if (deviceWrapper != null) {
            // send location and home to device driver
            boolean inTransit = withTiming("Device update") { deviceWrapper.generatePresenceEvent(memberObj, null, home, ctx) }  // places arg unused by driver; kept for the frozen app↔driver signature
            if ((state["inTransit-${memberId}"] == true) != inTransit) {   // compared with state itself, so a lost write is repaired next reply
                if (logEnable) log.debug("notifyChildDevice: ${showNamesInLogs() ? memberObj.firstName : memberId}: state changed: inTransit:${inTransit}")
                state["inTransit-${memberId}"] = inTransit
            }
            rtSet("inTransit-${memberId}", inTransit ? 1L : 0L)
            if (inTransit) ensureFastTimer()   // no-op while armed or ineligible
        } else {
            log.error("notifyChildDevice: device not found: ${externalId}")
        }
    } catch (e) {
        log.error("notifyChildDevice: Exception for member:${memberDisplayName(memberId)}: ${e}")
    }
}

private Map buildPlacesContext() {
    return [home: state.places?.find { it.id == settings.place }]
}

// per-poll context passed to the driver
private Map buildPollContext() {
    Map ctx = buildPlacesContext()
    ctx.cookies      = state["cookies"]
    ctx.showNames    = showNamesInLogs()
    ctx.showMapsLink = (settings.logShowMapsLink != false)
    ctx.useMiles     = getUnitIsMiles()   // null = not yet known; driver falls back to its local pref
    ctx.logRawPayload = getLogRawPayload()
    ctx.logDrivingTransitions = getLogDrivingTransitions()
    ctx.parkedClamp  = (settings.parkedClamp == true)   // the app's Early Parked Detection default
    ctx.timingStats  = (settings.timingStats == true)
    return ctx
}

// ----------------------------------------------------------------------------
// Place Alerts
// ----------------------------------------------------------------------------

/**
 * Works out which Life360 Places a member is in from a new location fix and sends arrive/leave
 * notifications for the alerts that match. Called after each changed location reaches the device.
 *
 * - Every place is tracked for every member, not only the watched ones, in state "placesIn-<memberId>"
 *   (placeId -> ms the member entered). Adding or changing an alert while someone is already there
 *   therefore sends nothing.
 * - A member's first fix (no stored state yet) is recorded without alerts.
 * - Inside = within the place's radius. Leaving needs the radius plus a buffer (25% of the radius, at
 *   least PLACE_EXIT_BUFFER_M), so GPS jitter at the edge doesn't flip in and out. A fix less accurate
 *   than the place's radius (or PLACE_MIN_ACCURACY_M) can't decide, so the previous answer stands.
 * - A place missing from state.places keeps its last answer (see below), so it never alerts.
 * - An arrive waits placeAlertShortStop minutes and a leave placeAlertShortTrip minutes in state
 *   "placePending-<memberId>"; the opposite move in that time cancels both alerts.
 */
private void checkPlaceAlerts(String memberId, memberObj, String mode) {
    if (!settings.placeAlertsEnabled || isEmpty(state.places)) return
    def loc = memberObj?.location
    Double lat = parseDouble(loc?.latitude)
    Double lng = parseDouble(loc?.longitude)
    if (lat == null || lng == null) return
    double accuracy = parseDouble(loc?.accuracy) ?: 0d
    long nowMs = now()

    String key = "placesIn-${memberId}"
    Map prev = state[key] as Map
    Map current = [:]
    state.places.each { p ->
        Double radius = parseDouble(p.radius)
        Double pLat = parseDouble(p.latitude)
        Double pLng = parseDouble(p.longitude)
        if (radius == null || pLat == null || pLng == null) return
        String placeId = p.id.toString()
        boolean wasIn = prev?.containsKey(placeId)
        if (accuracy > Math.max(radius, PLACE_MIN_ACCURACY_M)) {   // too rough to decide: keep the previous answer
            if (wasIn) current[placeId] = prev[placeId]
            return
        }
        double limit = wasIn ? radius + Math.max(PLACE_EXIT_BUFFER_M, radius * 0.25d) : radius
        if (distanceMeters(lat, lng, pLat, pLng) <= limit) current[placeId] = wasIn ? prev[placeId] : nowMs
    }
    // A place missing from the list right now (Setup's v3 Fetch Places leaves out newer places until the next
    // v6 refresh, or it was deleted in Life360) keeps its last answer, so it can't send a leave now or a
    // false arrive when it comes back.
    Set known = state.places.collect { it.id.toString() } as Set
    prev?.each { k, v -> if (!known.contains(k.toString())) current[k.toString()] = v }
    if (prev == current) return
    state[key] = current
    if (prev == null) return   // first fix for this member: learn where they are without alerting

    Set watched = placeAlerts().findAll { it.on && it.members.contains(memberId) }.collectMany { it.places } as Set
    if (!watched) return
    (current.keySet() - prev.keySet()).findAll { watched.contains(it) }.each { placeArrived(memberId, it.toString(), nowMs, mode) }
    (prev.keySet() - current.keySet()).findAll { watched.contains(it) }.each { placeLeft(memberId, it.toString(), nowMs, mode) }
}

private void placeArrived(String memberId, String placeId, long atMs, String mode) {
    changePlace(memberId, placeId, true, atMs, mode, settings.placeAlertShortStop)
}

private void placeLeft(String memberId, String placeId, long atMs, String mode) {
    changePlace(memberId, placeId, false, atMs, mode, settings.placeAlertShortTrip)
}

/**
 * Holds an arrive or leave alert for its Ignore Short Stops / Ignore Short Trips time. If the opposite alert for
 * this place is still being held, the member only drove past or stepped out, so neither is sent. An alert is
 * held even when no alert asks for its kind, so that a drive past also skips the leave alert, and a quick
 * return the arrive alert. mode is the hub's mode from before the member's device was updated, and is kept with the
 * alert: arriving home often changes the mode, and an alert limited to Away has to see the earlier one.
 */
private void changePlace(String memberId, String placeId, boolean arrived, long atMs, String mode, waitSetting) {
    Map pending = placePending(memberId)
    Map held = pending[placeId] as Map
    if (held && (held.arrived == true) == arrived) return   // same move seen twice (a lost state write): already held
    if (held) {
        pending.remove(placeId)
        savePlacePending(memberId, pending)
        if (logEnable) log.debug("Place Alerts: ${memberDisplayName(memberId)} ${arrived ? 'came back to' : 'only passed through'} ${placeLogName(placeId)}; no alerts")
        return
    }
    long waitMs = placeWaitMs(memberId, waitSetting)
    if (waitMs <= 0L) {
        sendPlaceAlerts(memberId, placeId, arrived, atMs, mode)
        return
    }
    pending[placeId] = [arrived: arrived, due: atMs + waitMs, at: atMs, mode: mode]
    savePlacePending(memberId, pending)
    schedulePlaceFlush()
}

/**
 * How long to hold an alert: the setting, but always past this member's next poll. A shorter wait would end
 * before the app could see that the member had already left or come back.
 */
private long placeWaitMs(String memberId, waitSetting) {
    long waitSecs = (waitSetting ?: "2").toInteger() * 60L
    if (waitSecs <= 0L) return 0L
    int pollSecs = (isMemberInTransit(memberId) && fastPollEligible()) ? dynamicPollFreqSecs() : pollFreqSecs()
    if (pollSecs > 0) waitSecs = Math.max(waitSecs, (long) (pollSecs + PLACE_POLL_SLACK_SECS))
    return waitSecs * 1000L
}

/**
 * The alerts that ask for this arrival or departure, in list order. The one place that decides it, for a new
 * alert and a held one. atMs and mode are from when the member arrived or left.
 */
private List matchingPlaceAlerts(String memberId, String placeId, boolean arrived, long atMs, String mode) {
    if (!settings.placeAlertsEnabled) return []
    String event = arrived ? "arrive" : "leave"
    return placeAlerts().findAll { alert ->
        alert.on && alert.members.contains(memberId) && alert.places.contains(placeId) && alert.events.contains(event) &&
            placeAlertAllows(alert, atMs, mode)
    }
}

/**
 * Whether an alert's Only During setting covers this moment. Anything left empty doesn't limit: no days is every
 * day, no From is the start of the day, no To is the end of it. A range past midnight belongs to the day it starts,
 * so Friday 10 PM to 6 AM covers early Saturday, not early Friday.
 */
private boolean placeAlertAllows(Map alert, long atMs, String mode) {
    if (alert.limit == "mode") return !alert.modes || alert.modes.contains(mode)
    if (alert.limit != "time") return true
    TimeZone tz = location.timeZone ?: TimeZone.getDefault()
    Date at = new Date(atMs)
    int day = at.format("u", tz).toInteger()   // 1 = Monday, as in PLACE_ALERT_DAYS
    int minute = at.format("H", tz).toInteger() * 60 + at.format("m", tz).toInteger()
    int from = alert.from ?: 0
    int to = alert.to ?: 1440   // unset, or midnight
    if (from < to) {
        if (minute < from || minute >= to) return false
    } else if (from > to) {
        if (minute >= to && minute < from) return false
        if (minute < to) day = (day == 1) ? 7 : day - 1
    }
    return !alert.days || alert.days.contains(day.toString())
}

// Held alerts are kept per member: replies for two members can be handled at the same moment, and with one
// shared map the later save would drop the other member's alert.
private Map placePending(String memberId) {
    String key = "placePending-${memberId}"
    return [:] + ((state[key] ?: [:]) as Map)
}

private void savePlacePending(String memberId, Map pending) {
    String key = "placePending-${memberId}"
    if (pending) state[key] = pending else state.remove(key)
}

/**
 * Scheduled by schedulePlaceFlush(): sends the held alerts whose wait is over.
 */
def flushPlaceAlerts() {
    sendHeldPlaceAlerts(now() + 1000L)
    schedulePlaceFlush()
}

/** Sends the held alerts due by dueBy, with the time the member actually arrived or left. */
private void sendHeldPlaceAlerts(long dueBy) {
    settings.users?.each { id ->
        String memberId = id.toString()
        Map pending = placePending(memberId)
        Map due = pending.findAll { k, v -> (v.due as long) <= dueBy }
        if (!due) return
        savePlacePending(memberId, pending.findAll { k, v -> !due.containsKey(k) })
        due.each { k, v ->
            boolean arrived = (v.arrived == true)
            sendPlaceAlerts(memberId, k.toString(), arrived, v.at as long, (v.mode ?: location.mode)?.toString())
        }
    }
}

/**
 * Arms flushPlaceAlerts for the earliest held alert. Also called by scheduleSlowTimer(), whose
 * unschedule() cancels every job.
 */
private void schedulePlaceFlush() {
    List dueTimes = (settings.users ?: []).collectMany { placePending(it.toString()).values().collect { v -> v.due as long } }
    if (!dueTimes) return
    long secs = Math.max(1L, (long) Math.ceil((dueTimes.min() - now()) / 1000d))
    runIn(secs, "flushPlaceAlerts")
}

/**
 * Sends every alert that matches. Each device is notified once: when two alerts share a device, the higher one
 * in the list decides the message.
 */
private void sendPlaceAlerts(String memberId, String placeId, boolean arrived, long atMs, String mode) {
    List alerts = matchingPlaceAlerts(memberId, placeId, arrived, atMs, mode)
    if (!alerts) return
    Set notified = [] as Set
    List messages = []
    alerts.each { alert ->
        List devs = placeAlertDevs(alert).findAll { !notified.contains(it.id.toString()) }
        if (!devs && messages) return   // a higher alert already notified all of its devices
        String msg = fillPlaceMessage(placeAlertTemplate(alert, arrived), memberFirstName(memberId), placeName(placeId), atMs)
        sendPlaceNotification(msg, devs)
        notified.addAll(devs.collect { it.id.toString() })
        if (!messages.contains(msg)) messages << msg
    }
    if (showNamesInLogs()) messages.each { log.info("Place Alerts: ${it}") }
    else log.info("Place Alerts: member:${memberId} ${arrived ? 'arrived at' : 'left'} place:${placeId}")
    List entries = (state.placeAlertLog ?: []) as List
    state.placeAlertLog = (messages.collect { [ms: atMs, text: it] } + entries).take(PLACE_ALERT_LOG_SIZE)
}

private void sendPlaceNotification(String msg, List devs) {
    devs.each { dev ->
        try {
            dev.deviceNotification(msg)
        } catch (e) {
            log.error("Place Alerts: ${dev?.displayName}: ${e}")
        }
    }
}

/** The alert's own notify devices, or the shared ones when it has none. */
private List placeAlertDevs(Map alert) {
    return (alert.devices ?: settings.placeAlertDevices ?: []).collect { it }
}

/** The alert's own message, or the shared one when it has none. */
private String placeAlertTemplate(Map alert, boolean arrived) {
    return arrived ? (alert.arriveMsg ?: settings.placeArriveMsg ?: PLACE_ARRIVE_MSG) : (alert.leaveMsg ?: settings.placeLeaveMsg ?: PLACE_LEAVE_MSG)
}

/** Send Test Alert on placeAlertPage: this alert's message to its devices, whatever its limits say. */
private void sendTestPlaceAlert(Integer id) {
    if (id == null || !placeAlertIds().contains(id)) return
    keepPlaceAlertOpen(id)
    state.placeAlertStatusPending = true   // tell the page to display the result on re-render
    Map alert = placeAlert(id)
    List devs = placeAlertDevs(alert)
    if (!devs) {
        state.placeAlertStatus = "<span style='color:#a00'>&#10007; Choose a notify device first.</span>"
        return
    }
    String name = alert.members ? memberFirstName(alert.members[0]) : "Alex"
    String place = alert.places ? placeName(alert.places[0]) : "School"
    boolean arrived = alert.events != ["leave"]
    String msg = fillPlaceMessage(placeAlertTemplate(alert, arrived), name, place, now()) + " (test)"
    sendPlaceNotification(msg, devs)
    state.placeAlertStatus = "<span style='color:#080'>&#10003; Sent: ${htmlText(msg)}</span>"
}

// ---- The list of alerts: ids in display order in state.placeAlertIds, each alert's settings in "pa<id>_<name>" ----

private List placeAlertIds() {
    if (state.placeAlertIds == null) convertSinglePlaceAlert()
    if (state.placeAlertIds == null) return [1]   // the converted alert, not readable yet
    return state.placeAlertIds.collect { it as Integer }
}

/**
 * 5.3.0 had one set of members, places and Alert When. Makes it the first alert, so it keeps working after an
 * update without opening the app. The old settings are left alone.
 *
 * A setting just written may not be readable until the next run, so state.placeAlertIds stays null until the new
 * ones are. Meanwhile placeAlerts() uses the old settings; otherwise the arrival that starts the conversion would
 * be lost.
 */
private void convertSinglePlaceAlert() {
    List members = settingList("placeAlertMembers")
    List places = settingList("placeAlertPlaces")
    if (!members && !places) {
        state.placeAlertIds = []
        return
    }
    if (settings["pa1_events"] != null) {   // written last, by an earlier call
        state.placeAlertIds = [1]
        log.info("Place Alerts: the earlier setup is now the first alert in the list")
        return
    }
    app.updateSetting("pa1_members", [type: "enum", value: members])
    app.updateSetting("pa1_places", [type: "enum", value: places])
    app.updateSetting("pa1_events", [type: "enum", value: singlePlaceAlertEvents()])
}

private List singlePlaceAlertEvents() {
    String when = settings.placeAlertWhen ?: "both"
    return (when == "both") ? ["arrive", "leave"] : [when]
}

private List placeAlerts() {
    List ids = placeAlertIds()
    if (state.placeAlertIds != null) return ids.collect { placeAlert(it) }
    return [placeAlert(1) + [members: trackedOnly(settingList("placeAlertMembers")), events: singlePlaceAlertEvents(), places: settingList("placeAlertPlaces")]]
}

private List trackedOnly(List memberIds) { return memberIds.findAll { (settings.users ?: []).contains(it) } }

/** One alert's settings with defaults filled in. from and to are minutes after midnight, or null when unset. */
private Map placeAlert(Integer id) {
    String prefix = "pa${id}_"
    return [
        id       : id,
        members  : trackedOnly(settingList(prefix + "members")),
        events   : settingList(prefix + "events"),
        places   : settingList(prefix + "places"),
        limit    : settings[prefix + "limit"] ?: "any",
        days     : settingList(prefix + "days"),
        from     : minuteOfDay(settings[prefix + "from"]),
        to       : minuteOfDay(settings[prefix + "to"]),
        modes    : settingList(prefix + "modes"),
        devices  : settings[prefix + "devices"],
        arriveMsg: settings[prefix + "arriveMsg"],
        leaveMsg : settings[prefix + "leaveMsg"],
        on       : settings[prefix + "on"] != false
    ]
}

private List settingList(String name) {
    def value = settings[name]
    if (value == null || value == "") return []
    return (value instanceof Collection) ? value.collect { it.toString() } : [value.toString()]
}

/**
 * Minutes after midnight for a time setting ("2026-12-24T14:30:00.000-0600"). Reads the clock time as it was
 * typed: the offset is the one in force when it was saved, so converting it would shift by an hour across DST.
 */
private static Integer minuteOfDay(value) {
    if (!value) return null
    def m = (value.toString() =~ /(\d{1,2}):(\d{2})/)
    return m.find() ? m.group(1).toInteger() * 60 + m.group(2).toInteger() : null
}

private static String clockText(int minute) {
    int hour = minute.intdiv(60) % 24
    return "${hour % 12 ?: 12}:${(minute % 60).toString().padLeft(2, '0')} ${hour < 12 ? 'AM' : 'PM'}"
}

/** "a", "a or b", "a, b or c" */
private static String joinText(List items, String word) {
    if (items.size() < 2) return items ? items[0].toString() : ""
    return items[0..-2].join(", ") + " ${word} " + items[-1]
}

/** Life360 and device names for an href title or description, which take plain text. */
private static String linkText(String s) { return s.replaceAll("[<>]", "") }

/** The alert as a sentence: "Emma or Noah arrives at School". */
private String placeAlertTitle(Map alert) {
    List verbs = [arrive: "arrives at", leave: "leaves"].findAll { k, v -> alert.events.contains(k) }.collect { k, v -> v }
    List parts = [
        joinText(alert.members.collect { memberFirstName(it) }, "or"),
        verbs.join(" or "),
        joinText(alert.places.collect { placeName(it) }.unique(), "or")
    ]
    return parts.collect { it ?: "\u2026" }.join(" ")
}

/** What's missing from an unfinished alert; otherwise when it applies and who is notified. */
private String placeAlertDetail(Map alert) {
    List missing = []
    if (!alert.members) missing << "members"
    if (!alert.events) missing << "when to alert"
    if (!alert.places) missing << "places"
    if (missing) return "Not finished: choose ${joinText(missing, 'and')}"
    List parts = [placeAlertLimitText(alert), placeAlertDevs(alert).collect { it.displayName }.join(", ") ?: "No notify device chosen"]
    if (!alert.on) parts.add(0, "Off")
    return parts.join(" \u00b7 ")
}

private String placeAlertLimitText(Map alert) {
    if (alert.limit == "mode" && alert.modes) return "Only in ${joinText(alert.modes, 'or')} mode"
    if (alert.limit != "time" || (!alert.days && alert.from == null && alert.to == null)) return "Any time"
    List days = alert.days.collect { it }.sort()
    String dayText
    if (!days || days.size() == 7) dayText = "Every day"
    else if (days == ["1", "2", "3", "4", "5"]) dayText = "Weekdays"
    else if (days == ["6", "7"]) dayText = "Weekends"
    else dayText = days.collect { PLACE_ALERT_DAYS[it]?.take(3) }.join(", ")
    if (alert.from == null && alert.to == null) return dayText
    return "${dayText}, ${clockText(alert.from ?: 0)} to ${clockText(alert.to ?: 0)}"
}

/**
 * The alert placeAlertPage is showing. The link's params may or may not come back when the page re-renders after a
 * change, and Copy moves on to the new alert without a new link, so the id is kept in state until
 * placeAlertsPage opens again.
 */
private Integer openedPlaceAlertId(params) {
    Integer linked = params?.alertId?.toString()?.toInteger()
    if (linked != null && linked != (state.placeAlertEdit?.linked as Integer)) state.placeAlertEdit = [linked: linked, id: linked]
    return state.placeAlertEdit?.id as Integer
}

/** A button was pressed on this alert's page. Another tab may have opened a different alert since, so show this one again. */
private void keepPlaceAlertOpen(Integer id) {
    if ((state.placeAlertEdit?.id as Integer) != id) state.placeAlertEdit = [linked: id, id: id]
}

/** Adds a new alert to the end of the list. @return false when the id is already there */
private boolean addPlaceAlert(Integer id) {
    List ids = placeAlertIds()
    if (ids.contains(id)) return false
    app.updateSetting("pa${id}_events".toString(), [type: "enum", value: ["arrive"]])
    state.placeAlertIds = ids + [id]
    return true
}

/** Copies the open alert to just below it and opens the copy. */
private void copyPlaceAlert(Integer id) {
    List ids = placeAlertIds()
    if (id == null || !ids.contains(id)) return
    keepPlaceAlertOpen(id)
    Integer newId = ids.max() + 1
    PLACE_ALERT_SETTINGS.each { name, type ->
        def value = settings["pa${id}_${name}".toString()]
        if (value == null) return
        if (name == "devices") value = value.collect { it.id.toString() }
        app.updateSetting("pa${newId}_${name}".toString(), [type: type, value: value])
    }
    int at = ids.indexOf(id) + 1
    state.placeAlertIds = ids.take(at) + [newId] + ids.drop(at)
    state.placeAlertEdit = [linked: state.placeAlertEdit.linked, id: newId]
    state.placeAlertStatusPending = true
    state.placeAlertStatus = "<span style='color:#080'>&#10003; This is the copy. Change what's different above.</span>"
}

/** Takes the open alert off the list. Its settings stay until placeAlertsPage opens, so Undo can bring it back. */
private void removePlaceAlert(Integer id) {
    List ids = placeAlertIds()
    if (id == null || !ids.contains(id)) return
    keepPlaceAlertOpen(id)
    state.placeAlertRemoved = [id: id, at: ids.indexOf(id)]
    state.placeAlertIds = ids - [id]
}

private void undoRemovePlaceAlert(Integer id) {
    if (id == null || (state.placeAlertRemoved?.id as Integer) != id) return
    keepPlaceAlertOpen(id)
    List ids = placeAlertIds() - [id]
    int at = state.placeAlertRemoved.at as Integer
    state.placeAlertIds = ids.take(at) + [id] + ids.drop(at)
    state.remove("placeAlertRemoved")
}

/** On opening the list: drops the settings of a removed alert, and alerts that were added but never filled in. */
private void tidyPlaceAlerts() {
    state.remove("placeAlertEdit")
    Integer removedId = state.placeAlertRemoved?.id as Integer
    if (removedId != null) {
        deletePlaceAlertSettings(removedId)
        state.remove("placeAlertRemoved")
    }
    List ids = placeAlertIds()
    List blank = ids.findAll { !settingList("pa${it}_members".toString()) && !settingList("pa${it}_places".toString()) }
    if (blank) {
        blank.each { deletePlaceAlertSettings(it) }
        state.placeAlertIds = ids - blank
    }
}

private void deletePlaceAlertSettings(Integer id) {
    PLACE_ALERT_SETTINGS.each { name, type -> app.removeSetting("pa${id}_${name}".toString()) }
}

private String fillPlaceMessage(String template, String name, String place, long atMs) {
    return template.replace("%name%", name ?: "").replace("%place%", place ?: "").replace("%time%", formatTime(atMs))
}

/**
 * Place Alerts page status: where each tracked member is, then the most recent alerts.
 */
private String placeStatusHtml() {
    Map names = trackedMemberOptions()
    Map placeNames = (state.places ?: []).collectEntries { [it.id, it.name] }
    String rows = names.collect { id, name ->
        Map inside = state["placesIn-${id}"] as Map
        String at
        if (inside == null) {
            at = "<span style='color:#666'>Waiting for a location update</span>"
        } else {
            Map here = inside.findAll { k, v -> placeNames.containsKey(k) }
            at = here ? here.collect { k, v -> "${htmlText(placeNames[k])} <span style='color:#666'>since ${formatTime(v as Long, true)}</span>" }.join(", ")
                      : "<span style='color:#666'>Not at a place</span>"
        }
        "<tr><td style='padding:4px 24px 4px 0'>${htmlText(name)}</td><td style='padding:4px 0'>${at}</td></tr>"
    }.join("")

    String recent = (state.placeAlertLog ?: []).collect { e ->
        "<div><span style='color:#666;display:inline-block;min-width:120px'>${formatTime(e.ms as Long, true)}</span>${htmlText(e.text)}</div>"
    }.join("")
    return "<div style='font-weight:bold'>Where Everyone Is</div><table style='border-collapse:collapse'>${rows}</table>" +
        "<div style='margin-top:14px;font-weight:bold'>Recent Alerts</div>" +
        (recent ?: "<small style='color:#666'>None yet</small>")
}

private String placeAlertsSummary() {
    if (!settings.placeAlertsEnabled) return "Off. Get a notification when someone arrives at or leaves a place"
    int count = placeAlertIds().count { settings["pa${it}_on".toString()] != false }
    return "On: ${count} ${count == 1 ? 'alert' : 'alerts'}"
}

private String placeName(String placeId) {
    return state.places?.find { it.id == placeId }?.name ?: "a place"
}

private String placeLogName(String placeId) {
    return showNamesInLogs() ? placeName(placeId) : placeId
}

private String memberFirstName(String memberId) {
    return state.members?.find { it.id == memberId }?.firstName ?: memberId
}

/**
 * Turning Place Alerts off forgets where everyone was, so turning it back on later starts fresh instead
 * of comparing against old positions.
 */
private void clearPlaceAlertState() {
    removeStateKeysWithPrefix(["placesIn-", "placePending-"])
    unschedule("flushPlaceAlerts")
}

/**
 * Places from the v6 API, used only by Place Alerts (its Refresh Places button and the background refresh).
 * v3 /circles/{id}/places, which Setup's Fetch Places still uses so nothing changes for existing installs,
 * leaves out places added recently in the Life360 app; v6 returns them all, with the same ids.
 * v6 items: [id, name, latitude, longitude, radiusMeters, kind, circleId, ownerId, alerts]. They're stored
 * in the v3 shape (numbers as strings, radiusMeters as radius) so everything that reads state.places,
 * including the HOME place sent to the driver, sees the same thing whichever call wrote it.
 * @return the places, or null when the reply has none
 */
private static List parseV6Places(json) {
    List items = (json instanceof Map && json.items instanceof List) ? json.items : null
    List places = items?.findAll { it?.id && it.latitude != null && it.longitude != null && it.radiusMeters != null }
        ?.collect { [id: it.id, name: it.name, latitude: it.latitude.toString(), longitude: it.longitude.toString(), radius: it.radiusMeters.toString()] }
    return places ?: null
}

/**
 * Refresh Places button on the Place Alerts page. Keeps the current list when the reply has no places.
 */
private void refreshPlacesFromV6() {
    state.placesRefreshStatusPending = true   // tell the page to display the result on re-render
    if (isEmpty(circle)) return
    def params = life360Params("/circles/${circle}/places", 6)
    def cookies = state["cookies"]
    if (cookies) params["headers"]["Cookie"] = cookies
    if (getLogRawPayload()) log.trace("refreshPlacesFromV6: GET ${params.uri}")
    try {
        httpGet(params) { response ->
            captureCookies(response)
            if (getLogRawPayload()) log.trace("refreshPlacesFromV6: ${response.status} ${response.data}")
            List places = (response.status == 200) ? parseV6Places(response.data) : null
            if (places) {
                if (places != state.places) {
                    state.places = places
                    forceNextDeviceUpdate()   // the HOME place may have changed size
                }
                if (logEnable) log.debug("refreshPlacesFromV6: ${places.size()} places: ${places.collect { showNamesInLogs() ? it.name : it.id }}")
                state.placesRefreshStatus = "<span style='color:#080'>&#10003; Places refreshed</span>"
            } else {
                log.warn("refreshPlacesFromV6: status:${response.status}, no places in the reply; keeping the current list")
                state.placesRefreshStatus = "<span style='color:#a00'>&#10007; Life360 sent no places (${response.status}); keeping the current list</span>"
            }
        }
    } catch (e) {
        handleException("refresh places", e)
        state.placesRefreshStatus = "<span style='color:#a00'>&#10007; Couldn't refresh places; keeping the current list</span>"
    }
}

/**
 * Re-reads the circle's places from the v6 API in the background (on the roster refresh, while Place
 * Alerts is on), so places added in Life360 show up without pressing Refresh Places. Keeps the current
 * list on any error or an empty reply.
 */
private void refreshPlacesInBackground() {
    if (isEmpty(circle)) return
    def params = life360Params("/circles/${circle}/places", 6)
    def cookies = state["cookies"]
    if (cookies) params["headers"]["Cookie"] = cookies
    asynchttpGet("handlePlacesResponse", params)
}

def handlePlacesResponse(response, data) {
    Integer status = response.status
    if (!status) {
        if (logEnable) log.debug("handlePlacesResponse: network error: ${response.getErrorMessage() ?: "(no details)"}")
        return
    }
    captureCookiesAsync(response)
    if (status != 200) {
        if (logEnable) log.debug("handlePlacesResponse: status:${status}; keeping the current places list")
        return
    }
    List places
    try {
        places = parseV6Places(response.json)
    } catch (e) {
        log.warn("handlePlacesResponse: could not read places: ${e.message}")
        return
    }
    if (!places || places == state.places) return
    state.places = places
    forceNextDeviceUpdate()   // record who is already at a new place before it can be watched; HOME may also have changed
    if (logEnable) log.debug("handlePlacesResponse: places list updated (${places.size()} places)")
}

private static Double parseDouble(value) {
    if (value == null) return null
    try {
        return value.toString().toDouble()
    } catch (ignored) {
        return null
    }
}

// great-circle distance in meters
private static double distanceMeters(double lat1, double lng1, double lat2, double lng2) {
    double dLat = Math.toRadians(lat2 - lat1)
    double dLng = Math.toRadians(lng2 - lng1)
    double sinLat = Math.sin(dLat / 2d)
    double sinLng = Math.sin(dLng / 2d)
    double a = sinLat * sinLat + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * sinLng * sinLng
    return 2d * EARTH_RADIUS_M * Math.asin(Math.sqrt(a))
}

/** "8:02 AM", or with dayIfNotToday "Nov 19, 8:02 AM" for a time before today, in the hub's time zone. */
private String formatTime(Long ms, boolean dayIfNotToday = false) {
    if (!ms) return ""
    TimeZone tz = location.timeZone ?: TimeZone.getDefault()
    Date d = new Date(ms)
    boolean today = d.format("yyyyMMdd", tz) == new Date().format("yyyyMMdd", tz)
    return d.format((dayIfNotToday && !today) ? "MMM d, h:mm a" : "h:mm a", tz)
}

void captureCookies(response) {
    try {
        response.getHeaders('Set-Cookie')?.each {
            def cookieVal = it.value?.tokenize(';')?.getAt(0)
            if (getLogRawPayload()) log.trace("captureCookies: Set-Cookie: ${it.value}")
            if (cookieVal && cookieVal.contains("=")) {
                mergeCookie(cookieVal)
            }
        }
    } catch (e) {
        log.error("captureCookies: ${e.message}")
    }
    if (getLogRawPayload()) log.trace("captureCookies: jar [${cookieJarSummary()}]")
}

/**
 * Summarize the current cookie jar for logs. Always safe to log: shows cookie NAMES
 * (e.g. "__cf_bm, _cfuvid") so you can confirm the Cloudflare cookies are present without
 * leaking their values. When logRawPayload is on, also appends a short value head per cookie
 * for deeper debugging. Used to watch jar health before/after a Cloudflare 403.
 */
private String cookieJarSummary() {
    String jar = state["cookies"] ?: ""
    if (!jar) return "empty"
    boolean raw = getLogRawPayload()
    return jar.tokenize(";").collect { entry ->
        int eq = entry.indexOf("=")
        if (eq <= 0) return entry
        String name = entry.substring(0, eq)
        if (!raw) return name
        String val = entry.substring(eq + 1)
        return "${name}=${val.take(8)}\u2026"
    }.join(", ")
}

void captureCookiesAsync(response) {
    // AsyncResponse headers.get("Set-Cookie") returns a plain String for a single header
    // but a ResponseHeaders object when multiple Set-Cookie headers are present (e.g. Cloudflare
    // sends __cf_bm and _cfuvid separately). Normalise to a list of strings before tokenizing.
    try {
        def raw = response.headers?.get("Set-Cookie")
        // Iterating ResponseHeaders yields entry objects with .key/.value (same as find{it.key...}?.value
        // used elsewhere in this file). Use .value to get the bare cookie string, not .toString() which
        // would include the header-name prefix ("Set-Cookie: __cf_bm=...").
        def cookieList = (raw instanceof String) ? [raw] : (raw ? raw.collect { it.value } : [])
        cookieList.each { cookie ->
            def cookieVal = cookie?.tokenize(';')?.getAt(0)
            // indexOf > 0 rejects both missing '=' and empty name (e.g. "=value")
            int eq = cookieVal ? cookieVal.indexOf('=') : -1
            if (eq > 0) {
                String name = cookieVal.substring(0, eq)
                boolean isNew = mergeCookie(cookieVal)
                if (logEnable) {
                    log.debug("captureCookiesAsync: ${isNew ? 'added' : 'updated'} '${name}'")
                }
                if (getLogRawPayload()) log.trace("captureCookiesAsync: Set-Cookie: ${cookieVal.take(60)}\u2026")
            } else if (logEnable) {
                log.debug("captureCookiesAsync: ignored malformed Set-Cookie (no name=value)")
            }
        }
        if (logEnable && cookieList.any { it?.indexOf('=') > 0 }) {
            log.debug("captureCookiesAsync: jar now [${cookieJarSummary()}]")
        }
    } catch (e) {
        log.error("captureCookiesAsync: ${e.class.simpleName}: ${e.message}")
    }
}

/**
 * Upsert a single "name=value" cookie into the jar, preserving every other cookie.
 * Parse existing jar -> upsert this name -> re-serialize. This is the U1 fix: a rotating
 * __cf_bm replaces only its own entry and never drops _cfuvid.
 * Returns true if the cookie name was newly added, false if it updated an existing one.
 */
private boolean mergeCookie(String cookieVal) {
    int eq = cookieVal.indexOf("=")
    String name = cookieVal.substring(0, eq)
    String value = cookieVal.substring(eq + 1)
    Map<String, String> jar = [:]
    (state["cookies"] ?: "").tokenize(";").each { entry ->
        int e2 = entry.indexOf("=")
        if (e2 > 0) jar[entry.substring(0, e2)] = entry.substring(e2 + 1)
    }
    boolean isNew = !jar.containsKey(name)
    jar[name] = value
    String merged = jar.collect { k, v -> "${k}=${v}" }.join(";")
    if (merged != state["cookies"]) state["cookies"] = merged
    return isNew
}

/**
 * Drop the session-bound cache (cookies + per-member backoff). Mirrors what
 * ha-life360's coordinator does when it sees a LoginError before re-auth.
 */
void clearSessionCache() {
    if (logEnable) log.debug("clearSessionCache: dropping cookie jar [${cookieJarSummary()}] + backoff (likely after auth failure)")
    state.remove("cookies")
    // only session-scoped keys — identity keys (inTransit) survive a re-auth so transit state
    // isn't lost when a token is merely re-pasted.
    removeStateKeysWithPrefix(MEMBER_STATE_PREFIXES_SESSION)
}

// memory first (current at once, even before an async handler's state is saved), state after a reboot
boolean isMemberInTransit(memberId) {
    Long m = rtGet("inTransit-${memberId}")
    return m != null ? m == 1L : (state["inTransit-${memberId}"] == true)
}

// cron for a repeat every secs seconds (under a minute) or whole minutes
private static String cronForSecs(int secs) {
    return secs < SECS_PER_MIN ? "0/${secs} * * * * ? *" : "0 */${(int)(secs / SECS_PER_MIN)} * * * ? *"
}

// ----------------------------------------------------------------------------
// Map View — renders all selected members on a single OpenStreetMap (Leaflet)
// page. No API key required. Reached via the /view mapping.
// ----------------------------------------------------------------------------
def renderView() {
    def members = []
    getChildDevices().each { dev ->
        def lat = dev.currentValue("latitude")
        def lng = dev.currentValue("longitude")
        if (lat == null || lng == null) return
        try {
            double dlat = (lat as Number).doubleValue()
            double dlng = (lng as Number).doubleValue()
            if (dlat == 0.0d && dlng == 0.0d) return
            members << [
                name      : (dev.currentValue("memberName") ?: dev.displayName ?: "?").toString(),
                lat       : dlat,
                lng       : dlng,
                avatar    : (dev.currentValue("avatar") ?: "").toString(),
                address   : (dev.currentValue("address1") ?: "").toString(),
                battery   : (dev.currentValue("battery") ?: "").toString(),
                presence  : (dev.currentValue("presence") ?: "").toString(),
                updated   : (dev.currentValue("lastLocationUpdate") ?: "").toString(),
                inTransit : (dev.currentValue("inTransit") ?: "false").toString()
            ]
        } catch (e) {
            if (logEnable) log.debug("renderView: skipping ${dev.displayName}: ${e}")
        }
    }

    // Unicode-escape <, >, & so they can't break out of the <script> block if a member
    // name or address contains "</script>" — Groovy's JsonBuilder does not HTML-escape these.
    String membersJson = new groovy.json.JsonBuilder(members).toString()
        .replace("&", "\\u0026")
        .replace("<", "\\u003c")
        .replace(">", "\\u003e")
    String apiKey = settings.googleMapsApiKey?.toString()?.trim()
    String html = isEmpty(apiKey) ?
        buildOsmMapHtml(membersJson, members.size()) :
        buildGoogleMapHtml(membersJson, members.size(), apiKey)
    render contentType: "text/html; charset=utf-8", data: html, status: 200
}

private String commonMapStyles() {
    return """
  html, body { height: 100%; margin: 0; padding: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; }
  #map { position: absolute; top: 0; bottom: 0; left: 0; right: 0; }
  .l360-avatar { border-radius: 50%; border: 3px solid #8652ff; box-shadow: 0 2px 6px rgba(0,0,0,0.4); background: #fff; object-fit: cover; }
  .l360-pin { width: 36px; height: 36px; border-radius: 50%; background: #8652ff; color: #fff; display: flex; align-items: center; justify-content: center; font-weight: bold; border: 3px solid #fff; box-shadow: 0 2px 6px rgba(0,0,0,0.4); font-size: 14px; }
  .l360-popup { font-size: 13px; min-width: 180px; }
  .l360-popup b { color: #8652ff; }
  .l360-popup .row { margin-top: 4px; color: #444; }
  .l360-empty { padding: 40px; text-align: center; color: #666; font-size: 16px; }
  .l360-status { position: absolute; top: 10px; right: 10px; z-index: 1000; background: rgba(255,255,255,0.9); padding: 6px 10px; border-radius: 6px; font-size: 12px; box-shadow: 0 1px 3px rgba(0,0,0,0.2); }
"""
}

private String popupBuilderJs() {
    return """
  function buildPopup(m) {
    var popup = '<div class="l360-popup"><b>' + escapeHtml(m.name) + '</b>';
    if (m.address)  popup += '<div class="row">' + escapeHtml(m.address) + '</div>';
    if (m.presence) popup += '<div class="row">Presence: ' + escapeHtml(m.presence) + '</div>';
    if (m.inTransit === 'true') popup += '<div class="row">Moving</div>';
    if (m.battery)  popup += '<div class="row">Battery: ' + escapeHtml(m.battery) + '%</div>';
    if (m.updated)  popup += '<div class="row">Updated: ' + escapeHtml(m.updated) + '</div>';
    popup += '</div>';
    return popup;
  }
  function escapeHtml(s) {
    return String(s).replace(/[&<>"']/g, function(c) {
      return { '&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;' }[c];
    });
  }
"""
}

private String buildOsmMapHtml(String membersJson, int count) {
    return """<!doctype html>
<html>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
<title>Life360 Map</title>
<link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css"
      integrity="sha256-p4NxAoJBhIIN+hmNHrzRCf9tD/miZyoHS5obTRR9BMY=" crossorigin="">
<script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"
        integrity="sha256-20nQCchB9co0qIjJZRGuk2/Z9VM+kNiyxNV1lvTlZBo=" crossorigin=""></script>
<style>${commonMapStyles()}</style>
</head>
<body>
${count == 0 ? '<div class="l360-empty">No members with location data yet.<br>Wait for the next poll, then refresh.</div>' : '<div id="map"></div><div class="l360-status" id="status">Loading\u2026</div>'}
<script>
  var members = ${membersJson};
  ${popupBuilderJs()}
  if (members.length > 0) {
    var map = L.map('map');
    L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', {
      maxZoom: 19,
      attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a>'
    }).addTo(map);

    var bounds = [];
    members.forEach(function(m) {
      var icon;
      if (m.avatar) {
        icon = L.divIcon({
          className: '',
          html: '<img class="l360-avatar" src="' + m.avatar + '" width="44" height="44">',
          iconSize: [44, 44],
          iconAnchor: [22, 22],
          popupAnchor: [0, -22]
        });
      } else {
        var initial = (m.name || '?').charAt(0).toUpperCase();
        icon = L.divIcon({
          className: '',
          html: '<div class="l360-pin">' + initial + '</div>',
          iconSize: [36, 36],
          iconAnchor: [18, 18],
          popupAnchor: [0, -18]
        });
      }
      L.marker([m.lat, m.lng], { icon: icon }).addTo(map).bindPopup(buildPopup(m));
      bounds.push([m.lat, m.lng]);
    });

    if (bounds.length === 1) {
      map.setView(bounds[0], 15);
    } else {
      map.fitBounds(bounds, { padding: [40, 40] });
    }

    document.getElementById('status').textContent = members.length + ' member' + (members.length === 1 ? '' : 's') + ' \u00b7 OSM \u00b7 auto-refresh 60s';
    setTimeout(function() { window.location.reload(); }, 60000);
  }
</script>
</body>
</html>
"""
}

private String buildGoogleMapHtml(String membersJson, int count, String apiKeyRaw) {
    String apiKey = apiKeyRaw
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
    return """<!doctype html>
<html>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
<title>Life360 Map</title>
<style>${commonMapStyles()}</style>
</head>
<body>
${count == 0 ? '<div class="l360-empty">No members with location data yet.<br>Wait for the next poll, then refresh.</div>' : '<div id="map"></div><div class="l360-status" id="status">Loading\u2026</div>'}
<script>
  var members = ${membersJson};
  ${popupBuilderJs()}
  async function initMap() {
    if (members.length === 0) return;
    var { Map, InfoWindow } = await google.maps.importLibrary('maps');
    var { AdvancedMarkerElement } = await google.maps.importLibrary('marker');

    var map = new Map(document.getElementById('map'), {
      mapTypeControl: true,
      streetViewControl: false,
      fullscreenControl: true,
      mapId: 'DEMO_MAP_ID'
    });
    var bounds = new google.maps.LatLngBounds();
    var infoWindow = new InfoWindow();

    members.forEach(function(m) {
      var pos = { lat: m.lat, lng: m.lng };
      var content;
      if (m.avatar) {
        content = document.createElement('img');
        content.className = 'l360-avatar';
        content.src = m.avatar;
        content.width = 44;
        content.height = 44;
      } else {
        content = document.createElement('div');
        content.className = 'l360-pin';
        content.textContent = (m.name || '?').charAt(0).toUpperCase();
      }
      var marker = new AdvancedMarkerElement({
        position: pos,
        map: map,
        title: m.name,
        content: content
      });
      marker.addListener('gmp-click', function() {
        infoWindow.setContent(buildPopup(m));
        infoWindow.open(map, marker);
      });
      bounds.extend(pos);
    });

    if (members.length === 1) {
      map.setCenter({ lat: members[0].lat, lng: members[0].lng });
      map.setZoom(15);
    } else {
      map.fitBounds(bounds, 60);
    }

    document.getElementById('status').textContent = members.length + ' member' + (members.length === 1 ? '' : 's') + ' \u00b7 Google \u00b7 auto-refresh 60s';
    setTimeout(function() { window.location.reload(); }, 60000);
  }
</script>
<script async defer src="https://maps.googleapis.com/maps/api/js?key=${apiKey}&libraries=marker&callback=initMap&v=weekly"></script>
</body>
</html>
"""
}
