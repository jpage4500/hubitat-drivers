# Google Photos File Manager

Pick photos from Google Photos, store them on your Hubitat hub, and show them as a slideshow on a dashboard.

Similar to Google Photos Cloud, except that the photos are saved to the hub's File Manager instead of a Google album:

- **Local network only** - photos load from `http://HUB_IP/local/...`, so they don't show on cloud dashboards
- **Limited by File Manager's free space** - the app shows how much is used and available
- **Google is only needed to add photos** - photos already on the hub keep showing without it

## Installation

1) Install "Google Photos File Manager" from Hubitat Package Manager (HPM)
2) Apps -> Add user app -> Google Photos File Manager
3) Name your first album and click **Create Album & Device**
4) Follow the Google setup below to add photos

If you install by hand, also enable OAuth: Apps Code -> Google Photos File Manager -> OAuth -> Enable OAuth in App.

## Google setup

Already using Google Photos Cloud? The same Client ID and Client Secret work here; skip to step 5.

1) Create a project in the [Google Cloud Console](https://console.cloud.google.com/)
2) APIs & Services -> Library -> enable **Google Photos Picker API**
3) Set up the OAuth consent screen (External) and add your Google account as a test user. While the app's publishing
   status is "Testing", Google ends the authorization after 7 days; publish it to avoid that.
4) Credentials -> Create credentials -> OAuth client ID -> **Web application**, with this authorized redirect URI:
   `https://cloud.hubitat.com/oauth/stateredirect`
5) Enter the Client ID and Client Secret in the Hubitat app, then click **Authorize App**

## Albums

Each album is a device with its own slideshow. Create one in the app, then use **View / add / remove photos** to:

- **Add** - opens Google Photos; pick photos and click Done. Videos are skipped, and picking a photo again doesn't duplicate it.
- **View** - click a photo
- **Remove** - select photos and delete them. The originals stay in Google Photos.

Deleting an album asks whether to keep its photos. Uninstalling the app always leaves them in File Manager.

## Dashboard

Add the album's device as an **Attribute** tile using the `image` attribute.

| Attribute | |
| --- | --- |
| `image` | current photo as an HTML `<img>` snippet |
| `imageUrl` | URL of the current photo |
| `index`, `total` | position in the album |
| `refreshTime` | seconds between photos |

Commands: `next`, `previous`, `pause`, `resume`, `refresh` (same as `next`)

## File names

File Manager doesn't have folders, so names follow [File Manager+](../file-manager-app/README.md):

```
folder_Kids_folder.marker
folder_Kids_2023-08-06-160257-IMG-0001-1a2b3c4d.jpg
```

Photos start with the date and time they were taken, so albums and slideshows run from oldest to newest (unless you turn on
shuffle). File Manager itself shows the date a photo was added.

Each album shows up as a folder in File Manager+, and images you add to or delete from that folder there are added to or
removed from the album. To turn a folder you already have into an album, create an album with the folder's name.
