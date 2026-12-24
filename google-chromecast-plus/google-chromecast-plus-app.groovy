import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap

/**
 * ------------------------------------------------------------------------------------------------------------------------------
 * ** Google Chromecast+ (App) **
 *
 * Discovers Google Cast / Chromecast devices on the LAN and lets you pick which ones to control from Hubitat.
 *
 * Discovery uses Hubitat's apps-only mDNS listener API (registerMDNSListener / getMDNSEntries, firmware
 * 2.4.1.151+) for the "_googlecast._tcp" service, with manual IP entry as a fallback. Selected devices are
 * created as child devices under a single top-level "Google Chromecast+" parent device (the same driver
 * runs in parent mode there and child mode on each Chromecast).
 *
 * Note: the hub fills its mDNS cache in the background AFTER the listener is registered, so discovery can
 * take 15-60s on first install. Results are accumulated into state so devices stay listed once seen.
 * ------------------------------------------------------------------------------------------------------------------------------
 **/

definition(

    name: 'Google Chromecast+',
    namespace: 'jpage4500',
    author: 'Joe Page',
    description: 'Discover and control Google Cast / Chromecast devices (status, media, TTS)',
    importUrl: 'https://raw.githubusercontent.com/jpage4500/hubitat-drivers/master/google-chromecast-plus/google-chromecast-plus-app.groovy',
    category: 'Convenience',
    menu: "Integrations",
    oauth: false,
    iconUrl: '',
    iconX2Url: '',
    iconX3Url: ''
)

preferences {
    page(name: 'mainPage')
}

@Field static final String DRIVER = 'Google Chromecast+'
@Field static final String PARENT_DRIVER = 'Google Chromecast+ Parent'
@Field static final String MDNS_SERVICE = '_googlecast._tcp'
@Field static final Integer DEFAULT_PORT = 8009
// how long a device can be missing from the hub's mDNS cache before its row is flagged as stale
// (~3 missed scans while background discovery is running; once it stops, the stamp is still refreshed by the
// synchronous scanMdns() on every page render, so a device that is actually present is never flagged)
@Field static final Long STALE_MS = 15 * 60 * 1000

// Discovery is a setup-time activity, so background scanning stops on its own instead of re-reading the hub's
// mDNS cache forever. Opening the app, hitting Done, a hub reboot, or Refresh Devices re-arms it.
@Field static final Integer DISCOVERY_WINDOW_MIN = 30

// relocateOffline: how soon an offline child may be pointed at its next candidate address if the last one gave no
// answer (a wrong address normally refuses at once, which moves the search on straight away), and how long it
// waits after trying them all (kept under 15 min, so a missed round doesn't leave a group silent for long; a
// probe only ever hits hosts in the current mDNS read, so retrying is cheap)
@Field static final Long RELOCATE_EVERY_MS = 50 * 1000
@Field static final Long RELOCATE_GIVE_UP_MS = 5 * 60 * 1000
// dni -> when that child last reported it couldn't be reached. Written from the children's threads, so it can't live in
// state; lost on a reboot, when RELOCATE_EVERY_MS takes over
@Field static final Map relocAnswered = new ConcurrentHashMap()

// ----------------------------------------------------------------------------
// lifecycle
// ----------------------------------------------------------------------------
def installed() { updated() }

def updated() {
    logDebug('updated')
    unsubscribe()
    unschedule()
    subscribe(location, 'systemStart', 'bootHandler')
    registerMdns(true)
    createParentDevice()
    syncChildren()
    def parent = getParentDevice()
    if (parent) {
        parent.setRefreshInterval((settings.refreshInterval ?: 60) as Integer)
        parent.setDebug(settings.debugOutput == true)   // single toggle -> broadcast to parent + all children
    }
    // debug logging auto-disables 24h after being enabled so verbose logs are never left on
    if (settings.debugOutput == true) {
        runIn(86400, 'debugOff')
        state.debugDisableMs = now() + 86400000     // when auto-off fires; surfaced on the main page
    } else {
        state.remove('debugDisableMs')
    }
    schedulePolling()
    state.remove('discoveryUntilMs')    // unschedule() above wiped the tick; force a fresh window
    armDiscovery()
}

def uninstalled() {
    def parent = getParentDevice()
    if (parent) parent.removeAllChildren()
    getChildDevices().each { deleteChildDevice(it.deviceNetworkId) }
}

// mDNS listener is cleared on reboot -> re-register on system start
def bootHandler(evt) {
    registerMdns(true)
    state.remove('discoveryUntilMs')    // the hub's mDNS cache is empty after a reboot; scan again
    armDiscovery()
}

// scheduled by updated() 24h after debug is enabled: clear the app toggle + broadcast off to parent/children
def debugOff() {
    logInfo('auto-disabling debug logging (24h elapsed)')
    app.updateSetting('debugOutput', [value: 'false', type: 'bool'])
    getParentDevice()?.setDebug(false)
    state.remove('debugDisableMs')
}

// throttled so rapid page re-renders don't spam the hub; force=true always re-registers
private void registerMdns(boolean force = false) {
    if (!force && state.lastRegisterMs && (now() - (state.lastRegisterMs as Long)) < 60000) return
    try {
        registerMDNSListener(MDNS_SERVICE)
        state.lastRegisterMs = now()
        state.mdnsAvailable = true
        logDebug("registered mDNS listener for ${MDNS_SERVICE}")
    } catch (e) {
        logWarn "registerMDNSListener unavailable (needs firmware 2.4.1.151+): ${e.message}"
        state.mdnsAvailable = false
    }
}

// central polling: ONE timer in the app refreshes every child (each child does a short on-demand
// connect -> GET_STATUS -> disconnect). Keeps all cadence + a single summary log in one place.
private void schedulePolling() {
    unschedule('pollDevices')
    Integer sec = (settings.refreshInterval ?: 60) as Integer
    if (sec < 60) schedule("0/${sec} * * * * ?", 'pollDevices')
    else schedule("0 0/${(sec / 60) as Integer} * * * ?", 'pollDevices')
}

def pollDevices() {
    def parent = getParentDevice()
    def kids = (parent?.getChildDevices()) ?: []
    logDebug("pollDevices: refreshing ${kids.size()} device(s)")
    kids.each { try { it.refresh() } catch (e) { logWarn "pollDevices: ${it} - ${e.message}" } }
    relocateNow()
}

// Called through the parent device whenever a child can't be reached (dni given), and by every poll. Coalesced into one
// run, so relocateOffline's state is only ever updated from relocateTick.
def relocateNow(String dni = null) {
    if (dni) relocAnswered[dni] = now()
    runInMillis(500, 'relocateTick', [overwrite: true])
}

def relocateTick() {
    def parent = getParentDevice()
    if (!parent) return
    try { relocateOffline(parent, (parent.getChildDevices() ?: []) as List) } catch (e) { logWarn "relocateOffline: ${e.message}" }
}

// A child that went offline may simply be at a new address: a Cast group moved to another member speaker
// (Google does this on its own), or a device got a new DHCP lease. Nothing else re-points an existing child -
// only Done does, and only if someone opens the app - so the device stays silently unreachable.
//
// While a child is offline, it is pointed at the next address to try (tryChildAddress), and its own connect tells us
// whether it worked: a wrong host refuses at once and the child reports back, the right one brings it online and ends
// the search. The child reads 'offline' the whole time. The search starts the moment the child goes offline (the child
// calls childWentOffline on the parent, which calls relocateNow), and moves on as soon as the child has reported back
// for the last address, or after RELOCATE_EVERY_MS if it hasn't. Addresses, in order:
//   1. any address the hub's mDNS cache lists for the device that it isn't already using;
//   2. for a GROUP, the same port on every other Cast device seen in the cache. Groups keep their port when
//      Google moves them, but the hub's cache often keeps the OLD record, so step 1 alone can't find them.
//      Nothing in the protocol says which group answered, so addresses known to be another group's are skipped.
// Once every candidate has been tried without success, the child goes back to the address it had when the search
// began (its own retries go there) and waits RELOCATE_GIVE_UP_MS before the next round, so a group deleted in
// Google Home doesn't churn forever.
//
// A search is only forgotten once the child is 'online' (or was disconnected by hand): a child that reads 'idle' was
// re-initialized in the middle of it and hasn't answered yet.
//
// A round starts over whenever the child reached 'online' since it began, even for a few seconds between two
// polls: Google can bounce a group between two speakers for minutes, and an address that just worked must not
// stay crossed off (seen 2026-12-08: .104 skipped as "tried", round given up while the group sat on .104).
private void relocateOffline(parent, List kids) {
    Map tried = (state.relocTried ?: [:]) as Map          // dni -> [addresses tried this outage]
    Map nextAt = (state.relocNextMs ?: [:]) as Map        // dni -> earliest next attempt
    Map since = (state.relocSince ?: [:]) as Map          // dni -> when this round started (ms)
    Map triedAt = (state.relocAt ?: [:]) as Map           // dni -> when it was last pointed at a new address (ms)
    Map home = (state.relocHome ?: [:]) as Map            // dni -> the address it had when this round started
    List lost = kids.findAll {
        String st = it.currentValue('connectionStatus')
        st == 'offline' || (st == 'idle' && nextAt[it.deviceNetworkId])
    }
    Set lostDnis = lost.collect { it.deviceNetworkId } as Set
    tried = tried.findAll { lostDnis.contains(it.key) }   // back online (or gone): forget its search
    nextAt = nextAt.findAll { lostDnis.contains(it.key) }
    since = since.findAll { lostDnis.contains(it.key) }
    triedAt = triedAt.findAll { lostDnis.contains(it.key) }
    home = home.findAll { lostDnis.contains(it.key) }
    lost.each { child ->
        String dni = child.deviceNetworkId
        if (since[dni] && wentOnlineSince(child, since[dni] as Long)) {
            logInfo "relocate: ${child.displayName} was online since its search began; starting over"
            [tried, nextAt, since, triedAt, home].each { it.remove(dni) }
        }
    }
    List due = lost.findAll {
        String dni = it.deviceNetworkId
        now() >= ((nextAt[dni] ?: 0L) as Long) || (triedAt[dni] && ((relocAnswered[dni] ?: 0L) as Long) > (triedAt[dni] as Long))
    }
    if (due) {
        scanMdns()                                        // synchronous read of the hub's cache
        if (((state.lastScanFound ?: 0) as Integer) > 0) {
            Map disc = state.discovered ?: [:]
            Long fresh = now() - 60000
            // hosts that are on the network right now: physical Cast devices (not groups) in this read
            List hosts = disc.values().findAll { it.lastSeenMs && (it.lastSeenMs as Long) >= fresh && it.deviceType != 'group' && (it.port as Integer) == DEFAULT_PORT }
                             .collect { it.ip as String }.unique()
            due.each { child ->
                String dni = child.deviceNetworkId
                Map d = disc[dni] as Map
                String cur = addrOf(child)
                List seen = (d && d.lastSeenMs && (d.lastSeenMs as Long) >= fresh) ? addrsOf(d) : []
                List options = seen.findAll { it != cur }
                boolean isGroup = child.getDataValue('deviceType') == 'group' || d?.deviceType == 'group'
                if (isGroup) {
                    String port = child.getDataValue('port') ?: "${DEFAULT_PORT}"
                    List others = othersAddrs(dni, disc, kids, fresh)
                    options += hosts.collect { "${it}:${port}".toString() }.findAll { it != cur && !options.contains(it) && !others.contains(it) }
                }
                List done = ((tried[dni] ?: []) as List)
                String next = options.find { !done.contains(it) }
                if (!next) {
                    if (options) logInfo "relocate: ${child.displayName} not found at any of ${options.size()} address(es); trying again in ${(RELOCATE_GIVE_UP_MS / 60000) as Integer} min"
                    String back = home[dni]
                    [tried, since, triedAt, home].each { it.remove(dni) }
                    nextAt[dni] = now() + RELOCATE_GIVE_UP_MS
                    if (back && back != cur) pointAt(parent, dni, back)
                    return
                }
                if (!since[dni]) { since[dni] = now(); home[dni] = cur }
                tried[dni] = done + [cur, next]
                nextAt[dni] = now() + RELOCATE_EVERY_MS
                triedAt[dni] = now()
                logInfo "relocate: ${child.displayName} is offline at ${cur}; trying ${next}${seen.contains(next) ? ' (listed in mDNS)' : ''}"
                pointAt(parent, dni, next)
            }
        }
    }
    state.relocTried = tried
    state.relocNextMs = nextAt
    state.relocSince = since
    state.relocAt = triedAt
    state.relocHome = home
}

private void pointAt(parent, String dni, String addr) {
    int i = addr.lastIndexOf(':')
    parent.tryChildAddress(dni, addr.substring(0, i), addr.substring(i + 1))
}

// addresses that belong to a different device: listed for it in this mDNS read, or where its child is online now.
// Entries without a uuid don't count: one of those can be a duplicate of the very group being looked for.
private List othersAddrs(String dni, Map disc, List kids, Long fresh) {
    List out = []
    disc.each { k, o -> if (k != dni && o.uuid && o.lastSeenMs && (o.lastSeenMs as Long) >= fresh) out += addrsOf(o as Map) }
    kids.each { if (it.deviceNetworkId != dni && it.getDataValue('uuid') && it.currentValue('connectionStatus') == 'online') out << addrOf(it) }
    return out
}

// true if the child's connectionStatus read 'online' at any point after startMs
private boolean wentOnlineSince(child, Long startMs) {
    try {
        return (child.statesSince('connectionStatus', new Date(startMs), [max: 50]) ?: []).any { it.value == 'online' }
    } catch (e) {
        logWarn "relocate: couldn't read ${child.displayName}'s connection history - ${e.message}"
        return false
    }
}

private String addrOf(child) { return "${child.getDataValue('ip')}:${child.getDataValue('port') ?: DEFAULT_PORT}".toString() }
private List addrsOf(Map d) { return ((d.addrs ?: ["${d.ip}:${d.port}"]) as List).collect { it.toString() } }

// ----------------------------------------------------------------------------
// UI
// ----------------------------------------------------------------------------
def mainPage() {
    registerMdns()          // ensure the listener is active as soon as the page is opened
    armDiscovery()
    createParentDevice()
    Map candidates = discoverDevices()
    dynamicPage(name: 'mainPage', title: '', install: true, uninstall: true) {
        section(header('Google Chromecast+')) {
            paragraph 'Discover Chromecast / Google Cast devices and create a Hubitat device for each one you want to monitor and control.'
        }
        section(header('Devices')) {
            if (candidates.isEmpty()) {
                paragraph "No devices found yet. Discovery reads the hub's mDNS cache &mdash; click <b>Rescan</b> and reopen, or add one by IP below."
            } else {
                Map childByDni = (getParentDevice()?.getChildDevices() ?: []).collectEntries { [(it.deviceNetworkId): it] }
                paragraph "<small>Checked devices are created in Hubitat. Uncheck to remove. Hit DONE to apply changes</small>"
                candidates.sort { it.value.name }.each { dni, d ->
                    input name: "sel_${cleanId(dni)}", type: 'bool', title: deviceRow(d, childByDni[dni]), defaultValue: true, submitOnChange: true
                }
            }
            input name: 'rescan', type: 'button', title: 'Refresh Devices'
            paragraph "<small>${discoveryStatus()}</small>"
            int staleCount = candidates.findAll { dni, d -> isStale(d) }.size()
            if (staleCount > 0) {
                paragraph "<small>${staleCount} device(s) above haven't answered mDNS for a while. <b>Forget</b> drops them from this list, and their Hubitat devices are removed when you click Done. A device that's only powered off comes back on its own &mdash; leave it alone unless it's really gone.</small>"
                input name: 'forgetStale', type: 'button', title: "Forget ${staleCount} device(s) not seen in mDNS"
            }
        }
        section(hideable: true, hidden: true, 'Add a device by IP') {
            paragraph 'For a device not auto-discovered (or on another subnet). It is added and connects immediately.'
            input name: 'manualIp', type: 'text', title: 'IP address', required: false, submitOnChange: true
            input name: 'manualName', type: 'text', title: 'Name (optional)', required: false, submitOnChange: true
            input name: 'addManual', type: 'button', title: 'Add device'
            if (state.manual) input name: 'clearManual', type: 'button', title: 'Clear manual entries'
        }
        section(header('Settings')) {
            input name: 'refreshInterval', type: 'number', title: 'Status refresh interval (seconds)', defaultValue: 60, range: '10..3600', submitOnChange: true
            input name: 'debugOutput', type: 'bool', title: 'Enable debug logging (auto-off after 24h)', defaultValue: false, submitOnChange: true
            paragraph "<small>Announcement volume and lead-in delay are set per device &mdash; open a Chromecast device to change them.</small>"
            paragraph '<small>Rule Machine strips &lt; and &gt; out of its text fields, so SSML typed in a rule never reaches the device. Write it with braces instead &mdash; <b>Hello {break time="2s"/} World</b> &mdash; and the driver converts it back.</small>'
        }
        section {
            if (settings.debugOutput == true && state.debugDisableMs) {
                paragraph "<span style='color:red'>Debug logging will be disabled at ${clockTime(new Date(state.debugDisableMs as Long))}</span>"
            }
            paragraph "<small>Selected/added devices become child devices under the '${DRIVER}' parent device. Click <b>Done</b> to apply.</small>"
        }
    }
}

def appButtonHandler(btn) {
    switch (btn) {
        case 'rescan':
            registerMdns(true)
            armDiscovery()
            scanMdns()
            break
        case 'addManual':
            if (!isEmpty(settings.manualIp)) {
                String ip = settings.manualIp.trim()
                String nm = settings.manualName?.trim()
                def list = state.manual ?: []
                if (!list.any { it.ip == ip }) {
                    list << [ip: ip, name: nm, port: DEFAULT_PORT]
                    state.manual = list
                }
                // create the child right away (also exercises the TLS connect)
                createParentDevice()
                def p = getParentDevice()
                if (p) p.createChild(manualDni(ip), nm, ip, "${DEFAULT_PORT}", null)
                logDebug("added manual device ${ip}")
                app.updateSetting('manualIp', [value: '', type: 'text'])
                app.updateSetting('manualName', [value: '', type: 'text'])
            }
            break
        case 'clearManual':
            state.manual = []
            break
        case 'forgetStale':
            forgetStale()
            break
    }
}

// ----------------------------------------------------------------------------
// discovery
// ----------------------------------------------------------------------------
// Extend the scanning window. A fresh window (or an expired one) also restarts the periodic tick and kicks
// off a scan right away; inside an active window this only pushes the deadline out.
private void armDiscovery() {
    boolean wasOff = ((state.discoveryUntilMs ?: 0L) as Long) < now()
    state.discoveryUntilMs = now() + (DISCOVERY_WINDOW_MIN * 60000L)
    if (!wasOff) return
    unschedule('discoveryTick')
    runEvery5Minutes('discoveryTick')
    runIn(6, 'scanMdns')    // give the hub a few seconds to populate its mDNS cache before the first read
    logInfo("discovery: scanning for new devices for the next ${DISCOVERY_WINDOW_MIN} minutes")
}

def discoveryTick() {
    if (now() > ((state.discoveryUntilMs ?: 0L) as Long)) {
        unschedule('discoveryTick')
        logInfo('discovery: background scanning stopped; open the app or press Refresh Devices to scan again')
        return
    }
    scanMdns()
}

// Background scanning stops on its own, so show whether it is still running - otherwise "my new device never
// showed up" has no visible explanation.
private String discoveryStatus() {
    Long until = (state.discoveryUntilMs ?: 0L) as Long
    String scan = 'background scanning idle &mdash; press <b>Refresh Devices</b> to scan again'
    if (until > now()) scan = "scanning for new devices until ${clockTime(new Date(until))}"
    return "mDNS: ${state.lastScanFound ?: 0} record(s) on the last scan &middot; ${scan}"
}

// Read the hub's current mDNS cache and merge into state.discovered (accumulates across renders/reboots-of-page).
def scanMdns() {
    try {
        // Reads the hub's already-populated mDNS cache synchronously (the hub keeps _googlecast._tcp warm).
        // Returns a Map<MAC, ChromeCastEndpoint bean>; bean properties: ip4Address, port, friendlyName,
        // deviceId (uuid), model, macAddress, txtProperties. NOTE: it's a bean, not a Map -> accessing a
        // property that doesn't exist throws, so only touch the real property names below.
        Map entries = hubitat.helper.NetworkUtils.getRawMDNSEndpointsByMACForServiceType('_googlecast._tcp.local.')
        logDebug("scanMdns: ${entries?.size() ?: 0} entries")
        def disc = state.discovered ?: [:]
        int found = 0
        Map byDni = [:]          // dni -> records from THIS read (one device can show up more than once)
        entries?.each { mac, v ->
            try {
                String ip = v.ip4Address
                if (ip) {
                    found++
                    String uuid = v.deviceId
                    String name = v.friendlyName ?: v.name ?: ip
                    Integer port = (v.port ?: DEFAULT_PORT) as Integer
                    String model = v.model
                    // the bean also carries the mDNS TXT records the code otherwise ignores; parse them for
                    // a device-type hint (audio/video/group) and the current receiver-status text (rs).
                    Map txt = parseTxt(v.txtProperties)
                    String deviceType = castDeviceType(txt.ca)
                    // A Cast GROUP is hosted by one of its member speakers, and Google moves it between members
                    // at will. The hub's cache can then hold a bare record for the group (SRV + address only: no
                    // TXT, so deviceId/model are empty) keyed by the NEW host speaker's MAC. Falling back to that
                    // MAC minted a second DNI for the same group - a duplicate child on Done - and the original
                    // child was never moved to the new address. The mDNS instance name ends in the 32-hex uuid
                    // (Google-Cast-Group-<uuid>, Google-Nest-Mini-<uuid>, ...), which is the same id cleanId()
                    // makes of deviceId, so a bare record lands on the device it belongs to.
                    boolean complete = !isEmpty(uuid)
                    if (!complete) uuid = uuidFromInstanceName(name)
                    String dni = "GoogleChromecastPlus-${cleanId((uuid ?: mac ?: ip).toString())}"
                    Map rec = [ip: ip, port: port, name: name, uuid: uuid, mac: mac?.toString(), model: model,
                               deviceType: deviceType, statusText: txt.rs, castVersion: txt.ve, complete: complete]
                    byDni[dni] = (byDni[dni] ?: []) + [rec]
                }
            } catch (ex) {
                logWarn "scanMdns: skipping ${mac}: ${ex.message}"
            }
        }
        byDni.each { String dni, List recs ->
            Map full = recs.find { it.complete }
            Map prev = disc[dni] ?: [:]
            Map d
            if (full) {
                d = [ip: full.ip, port: full.port, name: full.name, uuid: full.uuid, mac: full.mac, model: full.model,
                     deviceType: full.deviceType, statusText: full.statusText, castVersion: full.castVersion]
            } else if (prev.uuid) {
                // only a bare record this time: keep the name/model/type we already know - a bare record's name
                // is the instance name, and passing it on would rename the child device on the next Done
                d = new HashMap(prev)
                d.ip = recs[0].ip; d.port = recs[0].port
            } else {
                Map r = recs[0]
                d = [ip: r.ip, port: r.port, name: r.name, uuid: r.uuid, mac: r.mac, model: r.model,
                     deviceType: r.deviceType, statusText: r.statusText, castVersion: r.castVersion]
            }
            // every address this read saw for the device: when they disagree (one of them is a stale record for
            // a group that moved), relocateOffline() tries the others on a child that has gone offline
            d.addrs = recs.collect { "${it.ip}:${it.port}".toString() }.unique()
            d.lastSeenMs = now()                         // drives isStale(); entries are only pruned on request
            disc[dni] = d
        }
        // Entries the old MAC fallback filed for a bare group record (name = the instance name, no uuid) are
        // duplicates of the real group entry. Drop them, and their checkbox, so Done stops re-creating the
        // duplicate child (syncChildren deletes it once the entry is gone). But if the real entry is unchecked, the
        // duplicate is the device in use: keep it, at the group's current address (scans no longer update it).
        List dupes = disc.findAll { dni, d ->
            String real = isEmpty(d.uuid) ? realDniOf(d as Map) : null
            real && dni != real && disc.containsKey(real)
        }.keySet().toList()
        List inUse = dupes.findAll { dni -> !isSelected(realDniOf(disc[dni] as Map)) }
        inUse.each { dni ->
            Map real = disc[realDniOf(disc[dni] as Map)] as Map
            disc[dni] = (disc[dni] as Map) + [ip: real.ip, port: real.port, addrs: real.addrs, deviceType: real.deviceType, lastSeenMs: real.lastSeenMs]
        }
        dupes = dupes - inUse
        if (dupes) {
            dupes.each { dni -> disc.remove(dni); app.removeSetting("sel_${cleanId(dni)}") }
            logInfo "scanMdns: dropped ${dupes.size()} duplicate group entr${dupes.size() == 1 ? 'y' : 'ies'} keyed by a host speaker's MAC: ${dupes.join(', ')}"
        }
        // "not seen in mDNS" only means something if this read actually returned devices. An empty result is
        // routine (listener not registered yet, cache not filled, firmware without the API, a hub that just
        // rebooted) and must NOT make every known device look stale - that wiped a user's whole device list.
        state.lastScanFound = found
        // entries saved before lastSeenMs existed start their clock at the first scan that worked, so they get
        // the full STALE_MS grace period instead of being flagged the moment the app is upgraded
        if (found > 0) disc.each { dni, d -> if (!d.lastSeenMs) d.lastSeenMs = now() }
        state.discovered = disc
    } catch (e) {
        logWarn "scanMdns: NetworkUtils mDNS lookup failed (${e.message})"
        state.lastScanFound = 0      // no evidence -> nothing is stale (see isStale)
    }
}

// Build a dni -> [ip, port, name, uuid, source] map from accumulated mDNS results + manual entries.
Map discoverDevices() {
    scanMdns()
    Map candidates = [:]
    (state.discovered ?: [:]).each { dni, d -> candidates[dni] = [ip: d.ip, port: d.port, addrs: d.addrs, name: d.name, uuid: d.uuid, model: d.model, deviceType: d.deviceType, statusText: d.statusText, lastSeenMs: d.lastSeenMs, source: 'mdns'] }
    (state.manual ?: []).each { m ->
        candidates[manualDni(m.ip)] = [ip: m.ip, port: (m.port ?: DEFAULT_PORT), name: (m.name ?: m.ip), uuid: null, source: 'manual']
    }
    state.candidates = candidates
    return candidates
}

// Explicit prune (the 'Forget' button): drop every candidate currently flagged stale, plus its checkbox
// setting. Deliberately NOT something Done does on its own - discovery is the only record of these devices,
// and an empty or partial mDNS read would otherwise silently wipe the list. Their child devices go on the
// next Done, when syncChildren finds them missing from the candidates.
private void forgetStale() {
    Map cand = state.candidates ?: [:]
    List gone = cand.findAll { dni, d -> isStale(d) }.keySet().toList()
    if (gone.isEmpty()) { logInfo 'forgetStale: nothing flagged as stale'; return }
    Map disc = state.discovered ?: [:]
    gone.each { dni -> disc.remove(dni); app.removeSetting("sel_${cleanId(dni)}") }
    state.discovered = disc
    state.candidates = cand.findAll { !gone.contains(it.key) }
    logInfo "forgetStale: forgot ${gone.size()} device(s) not seen in mDNS: ${gone.join(', ')}"
}

private String cleanId(String s) { return (s ?: '').replaceAll('[^A-Za-z0-9]', '') }
// Cast mDNS instance names end in the device's 32-hex uuid ("Google-Cast-Group-b8719db1...f82e", sometimes
// with a "-1" after it); null otherwise
private String uuidFromInstanceName(String name) {
    def m = (name ?: '') =~ /(?i)-([0-9a-f]{32})(?:-\d+)?$/      // groups announce as ...-<uuid>-1
    return m.find() ? m.group(1).toLowerCase() : null
}
// the DNI an entry's instance name says it should have, or null
private String realDniOf(Map d) {
    String u = uuidFromInstanceName(d.name as String)
    return u ? "GoogleChromecastPlus-${u}".toString() : null
}
private String manualDni(String ip) { return "GoogleChromecastPlus-${cleanId(ip)}" }

// The mDNS bean's txtProperties shape isn't documented for Hubitat's NetworkUtils, so handle whatever it is:
// a Map<String,String>, a List/array of "key=value" strings, or a single space/newline-joined string.
// Logs the raw form once at debug so the real shape can be confirmed on a live hub. Returns [:] on anything odd.
private Map parseTxt(raw) {
    if (raw == null) return [:]
    // getClass() is blocked in the Hubitat sandbox, so log the raw value + instanceof flags instead (enough to ID the shape)
    if (!state.loggedTxtShape) { logDebug("parseTxt: raw txtProperties=${raw} (map=${raw instanceof Map}, list=${raw instanceof List})"); state.loggedTxtShape = true }
    Map out = [:]
    try {
        if (raw instanceof Map) {
            raw.each { k, val -> if (k != null) out[k.toString()] = val?.toString() }
        } else {
            def items = (raw instanceof List || raw instanceof Object[]) ? raw.toList() : raw.toString().split(/[\r\n ]+/).toList()
            items.each { entry ->
                String e = entry?.toString()
                int i = e ? e.indexOf('=') : -1
                if (i > 0) out[e.substring(0, i)] = e.substring(i + 1)
            }
        }
    } catch (ex) {
        logWarn "parseTxt: could not parse txtProperties (${ex.message})"
        return [:]
    }
    return out
}

// Map the Cast 'ca' capabilities bitmask to a coarse device type. Best-effort (bits are community-documented,
// not official): bit0=video-out, bit2=audio-out, bit5=multizone group. Returns 'unknown' when absent/unparseable.
private String castDeviceType(caValue) {
    if (caValue == null) return 'unknown'
    Integer ca
    try { ca = caValue.toString().trim() as Integer } catch (ignored) { return 'unknown' }
    if (ca & 0x20) return 'group'          // multizone -> speaker/display group
    if (ca & 0x01) return 'video'          // has video output -> TV / dongle / display
    if (ca & 0x04) return 'audio'          // audio out only -> speaker
    return 'unknown'
}

// A candidate that has dropped out of the hub's mDNS cache. Discovery only ever merges into
// state.discovered, so a device that was factory-reset or renamed (new deviceId -> new DNI), or a
// speaker/display group edited or deleted in Google Home (groups get a fresh deviceId), leaves its old
// entry behind forever - and since the checkbox defaults to checked, syncChildren keeps re-creating the
// child. Flagging those is what this is for; removing them is the 'Forget' button, never automatic.
//
// Staleness needs POSITIVE evidence, both parts required:
//   - the entry has a real lastSeenMs (a missing stamp means "unknown", never "gone"), and
//   - the last scan actually returned devices (an empty read says nothing about any single device).
// Without those two guards, a hub whose mDNS cache came back empty flagged every device as stale.
private boolean isStale(Map d) {
    if (d?.source != 'mdns' || !d.lastSeenMs) return false
    if (((state.lastScanFound ?: 0) as Integer) < 1) return false
    return (now() - (d.lastSeenMs as Long)) > STALE_MS
}

// Jump straight to a created child's device page. It goes INSIDE the checkbox's title (which is already HTML),
// floated right, so it sits at the right edge of the same row rather than on a line of its own - a table can't
// do it, since the toggle's markup is generated by the hub and can't be wrapped in cells of ours.
// target=_blank keeps the app page (and its unsaved checkbox state) put. The hub renders the title inside a
// <label>, and a click on interactive content in a label is not forwarded to its control, so following the
// link does not toggle the checkbox.
private String deviceLink(dev, String label) {
    return "<a href='/device/edit/${dev.id}' target='_blank' style='float:right;margin-left:12px;font-weight:normal'>${label} &#10697;</a>"
}

// one selectable row: name/ip/model + a live-status line pulled from the created child (if any)
private String deviceRow(Map d, child) {
    // floated first so it lands on the first line of the row instead of after the status line
    String s = child ? deviceLink(child, 'View') : ''
    s += "<b>${d.name}</b> &mdash; ${d.ip}"
    if (d.model) s += " &middot; ${d.model}"
    if (d.deviceType && d.deviceType != 'unknown') s += " &middot; ${d.deviceType}"
    if (d.source == 'manual') s += " &middot; <i>manual</i>"
    // before the device is added we have no child to query; fall back to the mDNS receiver-status text (rs)
    String extra = d.statusText ?: 'not added yet'
    if (child) {
        String cs = child.currentValue('connectionStatus') ?: 'idle'
        String ps = child.currentValue('playbackStatus')
        if (ps && !(ps in ['IDLE', 'OFFLINE', 'UNKNOWN'])) {
            extra = ps.toLowerCase()
            String t = child.currentValue('mediaTitle')
            String a = child.currentValue('currentApp')
            if (t) extra += " &middot; ${t}" else if (a && a != 'none') extra += " &middot; ${a}"
        } else {
            extra = cs
            // "since" only reads well for the sticky states, so append it just for online/offline. the driver
            // keeps connectionStatus on those two outcomes (no transient "connecting"), so the timestamp of the
            // current event is a stable "online since 12:42 AM" that doesn't reset on every poll/reconnect
            if (cs in ['online', 'offline']) {
                Date since = child.currentState('connectionStatus')?.date
                if (since) extra += " since ${clockTime(since)}"
            }
        }
    }
    // flag a row the hub has not seen for a while; isStale guarantees lastSeenMs is set
    if (isStale(d)) extra = "not seen in mDNS since ${clockTime(new Date(d.lastSeenMs as Long))}"
    return s + "<br><span style='font-size:smaller;color:#666'>${extra}</span>"
}

// ----------------------------------------------------------------------------
// child / parent devices
// ----------------------------------------------------------------------------
private String parentDni() { "GoogleChromecastPlus-parent-${app.id}" }

private void createParentDevice() {
    def parent = getChildDevice(parentDni())
    if (!parent) {
        try {
            parent = addChildDevice('jpage4500', PARENT_DRIVER, parentDni(),
                [label: 'Google Chromecast+', isComponent: true, name: PARENT_DRIVER])
            parent.initialize()
            logInfo 'createParentDevice: created parent device'
        } catch (e) {
            logError "createParentDevice: failed - is the '${PARENT_DRIVER}' driver installed? ${e.message}"
        }
    }
}

private getParentDevice() { getChildDevice(parentDni()) }

// reconcile wanted devices (a checkbox per candidate, checked by default) against existing child devices
private void syncChildren() {
    def parent = getParentDevice()
    if (!parent) { logError 'syncChildren: no parent device'; return }
    Set wanted = [] as Set
    Set gone = [] as Set        // unchecked manual entry -> forget the entry, not just the child
    List manual = state.manual ?: []
    (state.candidates ?: [:]).each { dni, d ->
        if (isSelected(dni)) {
            Map a = addressFor(parent, dni, d)
            parent.createChild(dni, d.name, a.ip, "${a.port}", d.uuid, d.deviceType); wanted << dni
        } else if (d.source == 'manual') {
            // nothing re-discovers a manual entry, so unchecking has to drop the entry itself - otherwise
            // it stays a candidate and (with the checkbox defaulting to checked) comes back on the next Done
            manual = manual.findAll { manualDni(it.ip) != dni }
            gone << dni
        }
        // a discovered (mDNS) entry is NEVER dropped here, checked or not: unchecking already deletes the
        // child device, and the row stays listed so a powered-off device can be re-checked later. Pruning
        // the list is the explicit 'Forget devices not seen in mDNS' button (forgetStale).
    }
    state.manual = manual
    if (gone) {
        // prune the render-time candidate cache too, and don't leave orphan checkbox settings behind
        state.candidates = (state.candidates ?: [:]).findAll { !gone.contains(it.key) }
        gone.each { app.removeSetting("sel_${cleanId(it)}") }
        logInfo "syncChildren: forgot ${gone.size()} device(s): ${gone.join(', ')}"
    }
    parent.getChildDevices().each { child ->
        if (!wanted.contains(child.deviceNetworkId)) parent.deleteChild(child.deviceNetworkId)
    }
}
// The address Done gives a child: the scanned one, unless the child is online where it is - mDNS often has only the old
// record of a moved group, which must not pull a working device back to its old host. A child that hasn't connected yet
// ('idle') keeps its address if this read also listed it.
private Map addressFor(parent, String dni, Map d) {
    def child = parent.getChildDevices()?.find { it.deviceNetworkId == dni }
    String st = child?.currentValue('connectionStatus')
    if (child && st != 'offline') {
        if ((st == 'online' && child.getDataValue('ip')) || (d.addrs && addrsOf(d).contains(addrOf(child)))) {
            return [ip: child.getDataValue('ip'), port: child.getDataValue('port') ?: DEFAULT_PORT]
        }
    }
    return [ip: d.ip, port: d.port]
}
private boolean isSelected(String dni) { return settings["sel_${cleanId(dni)}"] != false }  // checked by default

// ----------------------------------------------------------------------------
// util
// ----------------------------------------------------------------------------
private String header(String text) {
    return "<div style='color:#ffffff;font-weight: bold;background-color:#8652ff;padding-top: 10px;padding-bottom: 10px;border: 1px solid #000000;box-shadow: 2px 3px #8B8F8F;border-radius: 10px'><image style='padding: 0px 10px 0px 10px;' src=https://raw.githubusercontent.com/jpage4500/hubitat-drivers/master/google-chromecast-plus/chromecast.png width='50'> ${text}</div>"
}

private boolean isEmpty(def v) { return v == null || (v instanceof String && v.trim().isEmpty()) }

// short local clock time, e.g. "12:42 AM" (hub-local via the JVM default timezone, as in the other drivers)
private String clockTime(Date d) { d ? d.format('M/d h:mm a') : '' }

// same "GC+ [App] " prefix as the driver, so the Logs filter "GC+" shows app + all devices together
private void logDebug(msg) { if (settings.debugOutput) logAppAt('debug', msg) }
private void logInfo(msg)  { logAppAt('info',  msg) }
private void logWarn(msg)  { logAppAt('warn',  msg) }
private void logError(msg) { logAppAt('error', msg) }
// The Hubitat sandbox rejects a computed method name: log."${level}"(...) fails to compile with
// "Expression [MethodCallExpression] is not allowed" (SecurityException) on current firmware, which takes
// the whole app down at install. Dispatch by hand instead.
private void logAppAt(String level, msg) {
    String out = "GC+ [App] ${msg}"
    switch (level) {
        case 'debug': log.debug(out); break
        case 'warn':  log.warn(out);  break
        case 'error': log.error(out); break
        default:      log.info(out)
    }
}
