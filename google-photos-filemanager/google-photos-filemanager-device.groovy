/**
 * ------------------------------------------------------------------------------------------------------------------------------
 * ** Google Photos File Manager Device **
 *
 * Child device for the "Google Photos File Manager" app. Each device shows one album stored in File Manager and exposes
 * an `image` attribute (an <img> HTML snippet) to display on a Hubitat dashboard as an Attribute tile.
 *
 * All work lives in the parent app; commands here just delegate, passing this device's network id so the parent
 * knows which album to act on.
 *
 *  Changes:
 *  1.0.0 - 12/29/26 - initial version
 * ------------------------------------------------------------------------------------------------------------------------------
 **/

metadata {
    definition(name: 'Google Photos File Manager Device', namespace: 'jpage4500', author: 'Joe Page',
        importUrl: 'https://raw.githubusercontent.com/jpage4500/hubitat-drivers/master/google-photos-filemanager/google-photos-filemanager-device.groovy') {
        capability 'Refresh'

        attribute 'image', 'string'         // HTML snippet
        attribute 'imageUrl', 'string'      // plain URL of the same photo
        attribute 'mediaType', 'string'
        attribute 'index', 'number'
        attribute 'total', 'number'
        attribute 'refreshTime', 'number'

        command 'next'
        command 'previous'
        command 'pause'
        command 'resume'
    }
}

def uninstalled() {
    parent?.childCommand(device.deviceNetworkId, 'removed')
}

def refresh() {
    next()
}

def next() {
    parent.childCommand(device.deviceNetworkId, 'next')
}

def previous() {
    parent.childCommand(device.deviceNetworkId, 'previous')
}

def pause() {
    parent.childCommand(device.deviceNetworkId, 'pause')
}

def resume() {
    parent.childCommand(device.deviceNetworkId, 'resume')
}
