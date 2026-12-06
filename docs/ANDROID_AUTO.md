# Android Auto

Spotifeur works in Android Auto (projection from the phone). Android Automotive OS, where the car runs
Android without a phone, is out of scope.

The app is a media app in Android Auto's sense: a `MediaLibraryService` from Media3. Android Auto draws
the screens; Spotifeur provides the browse tree, content styles, covers, metadata and actions. The Car
App Library (`androidx.car.app`, media templates) is not used: Android Auto's "Unknown sources" setting
lets sideloaded media apps built on a `MediaBrowserService` appear, but not Car App Library apps.

## Architecture

```
                 phone screens                         Android Auto, notification, media buttons
                      │                                              │
             SpotifyPlayer (facade)                           MediaLibrarySession
                      │ in-process, main thread                      │
                      └──────────────► QueueEngine ◄─────────────────┤ onSetMediaItems, custom commands
                                           │                         │
                                       ExoPlayer                AutoLibrary ──► SpotifeurModel (one per process)
                                                                     │              library, likes, pins, history,
                                                               ArtworkProvider      downloads, search, radio
```

- **`SpotifeurPlaybackService`** (`playback/`) is a `MediaLibraryService`. It owns ExoPlayer, the
  `QueueEngine` and the `MediaLibrarySession`. It accepts the app itself, trusted controllers, Android
  Auto (`isAutoCompanionController`), Automotive, the media notification and, in debug builds, Google's
  Media Controller Test. `CarMode.active` is true while an Android Auto controller is connected.
- **`QueueEngine`** (`playback/`) is the queue, moved out of `SpotifyPlayer`: the window kept in the
  player (20 tracks behind, 100 ahead, refilled 50 at a time), the queue's own shuffle (Media3's shuffle
  mode stays off, `COMMAND_SET_SHUFFLE_MODE` is not offered), the user's queue, repeat all, radio
  continuation, Skibidisong and `SpotifeurTiming`. It reacts to player events, so the queue keeps
  growing with the phone locked. The arithmetic is in `QueueWindow`, tested on the JVM.
- **`SpotifyPlayer`** keeps its API for the screens and forwards each command to the engine in the same
  process; commands given before the service exists wait for it. The screens bind the service while
  they exist, as before.
- **`SpotifeurModel`** is one model per process instead of an `AndroidViewModel`: the screens and the
  service read the same library, likes, pins and account. A like given in the car is the same state
  the phone shows, offline too (pending likes are kept as before). It runs on the main thread, its
  only writer.
- **`AutoLibrary`** (`auto/`) answers the session's library callbacks: root, children, items, search,
  playing from the tree and by voice, resumption and custom commands. `BrowseTree` decides the shape of
  the tree as pure functions; `AutoItems` turns its nodes into media items.
- **`ArtworkProvider`** (`auto/`) serves covers to Android Auto, which only reads `content://` and
  `android.resource://` addresses.

### Cold start

Android Auto may start the service before any screen, with the process dead. The service restores the
saved Spotify session at once (`SpotifyAccount.ready`). Until it is known, new queues wait up to 5 s,
since it decides whether Spotify tracks play from Spotify or from YouTube Music; items built earlier are
re-resolved once it is known.

### Queue persistence and resumption

The queue is saved to `noBackupFilesDir/queue-snapshot.json`: up to 500 tracks around the current one,
its position, the queue's shuffle, the repeat mode and the context's title. It is written off the main
thread on track changes, on pause and every 10 s while playing. `onPlaybackResumption` restores it; with
`isForPlayback = false` it only returns the current track's metadata. The phone app does not restore it
on its own after the process died: its behaviour is unchanged.

## Media IDs

Every media ID is stable, unique within its parent, URL-encodes its free parts and holds nothing
personal beyond catalogue IDs and a query typed in the car. `MediaIdsTest` checks every round trip.

| Media ID | Item |
| --- | --- |
| `aa:root` | Root (browsable) |
| `aa:recent` | Root for Android Auto's suggestions (`isRecent`): the last queue |
| `aa:resume` | The last queue, playable |
| `aa:tab:home` · `aa:tab:library` · `aa:tab:playlists` · `aa:tab:downloads` | Tabs |
| `aa:albums` · `aa:artists` · `aa:local` | Library categories |
| `aa:artist:<id>` | Artist page |
| `aa:col:<id>` | Playlist, album or the liked songs (`spotify:collection:tracks`) |
| `aa:playall:<context>` · `aa:shuffle:<context>` | Play or shuffle a whole context |
| `aa:t:<context>:<index>:<trackId>` | A track within its context: playing it plays the context from there |
| `aa:search:<query>:<trackId>` | A search result: it plays, then a radio follows |

A context is a collection ID or one of `@local` (device files), `@downloads`, `@recent`, `@pins` and
`@top:<artistId>` (an artist's popular tracks).

## Browse tree

The root reads `EXTRAS_KEY_ROOT_CHILDREN_LIMIT` (4 when absent). With four, it shows **Home**,
**Library**, **Playlists** and **Downloads**, with monochrome white 24 dp vector icons as resource
addresses. With three, Downloads moves into Library; with two, Playlists does too.

| Node | Content | Style |
| --- | --- | --- |
| Home | Liked songs card, then "Pinned", then "Recently played" (collections played from the car, then recent tracks of the history, without repeats) | grid |
| Playlists | Liked songs, then "Spotify", "Multi-service" and "YouTube Music" groups; empty groups left out | grid |
| Library | Liked songs, Albums (grid), Artists (grid), Phone files (list) | category list |
| Downloads | Downloaded collections (grid), then downloaded tracks that belong to none (list). Works offline | grid / list |
| Collection | "Play" and "Shuffle", then its tracks | list |
| Artist | "Popular" (list, "Play" first), then "Releases" (grid) | per item |

Items of a group are consecutive, with `EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE`. Tracks carry title,
artist, album, duration (the progress bar shows from the start), cover, `MEDIA_TYPE_MUSIC` and the
download status. Android Auto does not page: grids stop at 100 items and track lists at 500, while
"Play" and "Shuffle" always play the whole context. A long playlist starts at once from what the device
knows; the rest joins the queue once read.

What is on the device is served first (the library is read from disk on a cold start); a node only the
network knows gets 5 s, then a short localized error. Without a Spotify account and without guest mode,
the root answers `ERROR_SESSION_AUTHENTICATION_EXPIRED` with an action that opens the phone app.
Subscribed nodes are notified of library changes, at most every 300 ms.

## Covers

`ArtworkProvider`, authority `${applicationId}.artwork`, exported and read only:

- `content://<authority>/web?u=<https address>&s=<size>`: covers from `i.scdn.co`, `mosaic.scdn.co`,
  `image-cdn-*.spotifycdn.com`, `*.ytimg.com`, `*.googleusercontent.com` and `*.ggpht.com` only (HTTPS,
  port 443, no user info);
- `content://<authority>/album/<albumId>`: MediaStore album art of device files (the app holds the
  permission; Android Auto does not);
- `content://<authority>/cover/<name>.jpg`: covers of multi-service playlists, from the app's own
  folder only;
- `content://<authority>/res/liked`: the liked songs card.

No file path is ever taken from an address; `ArtworkPolicyTest` checks the allow list. Covers of the
user's own files are only given to the app, Android Auto, the system UI and, in debug builds, Media
Controller Test. Output is always a square JPEG (quality 90): YouTube's 4:3 thumbnails of 16:9 videos
lose their dark bars, then every picture is cropped to its centre square. The size follows
`EXTRAS_KEY_MEDIA_ART_SIZE_PIXELS` between 512 and 1024 px; the playing screen gets 1024 px. Covers are
cached in `noBackupFilesDir/aa-art/` (128 MB at most), downloaded with a 4 s timeout, four at a time,
offline from the cache only; a placeholder is served otherwise.

Player items point at the provider; the original address stays in their extras (`imageUrl`) and
`musicOf()` reads it first, so the phone's screens still load covers from HTTPS through Coil. The
session decodes covers at 1024 px at most (`CacheBitmapLoader`). The next two covers are prefetched
while playing in the car.

## Playing, search and voice

- **From the tree.** A track plays within its context from its position; "Play" and "Shuffle" use the
  whole context. `onSetMediaItems` hands the window to Media3 and keeps the rest of the context in the
  engine; refills wait until the player shows that window, so an earlier refill cannot mix two contexts.
- **Search.** Spotify (with an account), YouTube Music and device files, ranked as on the phone's
  search screen, without touching it. Results are grouped: songs (10), artists, albums, playlists.
  Media3 browsers are notified as each source answers; older browsers, Android Auto among them, once
  the search is complete or after 5 s. Offline: device files and downloads only.
- **Voice** (`playFromSearch`, and `MEDIA_PLAY_FROM_SEARCH` to the app). An empty request resumes the
  last queue, or shuffles the liked songs. A playlist focus looks in the user's playlists first; an
  artist plays their popular tracks, then a radio; an album plays the album; a song plays, then a radio.
  Spotifeur is installed outside the store: whether the assistant routes a request to it at all is up
  to the assistant.

## Controls

- **Playing screen** (`setMediaButtonPreferences`, Android Auto controllers only): like, the queue's
  shuffle, repeat (off, all, one) and radio from the current track, with Media3 icons and the app's own
  drawables for older hosts. They follow the state. The phone's notification is unchanged.
- **Browse actions** (`setCommandButtonsForMediaItems`): tracks offer add to queue, play next and like;
  collections offer shuffle. A controller's `maxCommandsForMediaItems` is respected.
- **Errors** reach Android Auto as short messages in the phone's language ("Connection lost", "Not
  available offline", "This track cannot be played"). Unavailable tracks are still skipped.

## On the road

With Android Auto connected:

- **Buffer.** `RoadLoadControl` reads up to 240 s of the current track ahead and starts again below
  120 s, enough for a tunnel. At 320 kbit/s that is about 10 MB. On the phone the buffer stays at
  Media3's 50 s. Next-track preloading stays at 30 s.
- **Preloading.** Settings → Playback → Android Auto → "Preload on mobile data too", on by default: the
  next tracks (`preloadTracks`) are preloaded on mobile data even when that is off for the phone, in the
  mobile data quality.
- **Network changes** follow `NetworkMonitor`: an interrupted request is retried at once
  (`ResilientLoadPolicy`, up to 6 retries, 2 s apart at most) at the same position; offline, cached and
  downloaded audio plays and the rest is skipped.
- **Browsing never waits for the network**: disk first, 5 s for the rest.
- **Warm-up** on connection: the Spotify session, the model, the library and the covers of the home tab.
- The service does not stop when the phone's task is removed while a car is connected. Audio focus
  ducks for navigation prompts and pauses for calls; disconnecting the car pauses
  (`handleAudioBecomingNoisy`).
- Logs tagged `SpotifeurAuto`: time to the root, to each list, to audible audio, load retries and
  buffer stalls. No identifiers are logged.

Settings → Playback → Android Auto also has "Show the source in subtitles" (Spotify, YouTube Music or
Phone after the artist), off by default.

## Building and installing

- CI builds the F-Droid edition as a release (`-Pfdroid=true`): no Spotify engine, so Spotify tracks
  play through their YouTube Music match and tracks play completely. It is installed as
  `fr.spotifeur.auto` (`-PspotifeurTestApplicationId=fr.spotifeur.auto`), next to a regular
  installation. Every new authority uses `${applicationId}`.
- Signing: with the `SPOTIFEUR_KEYSTORE_BASE64` and `SPOTIFEUR_KEYSTORE_PASSWORD` repository secrets,
  CI signs with that key (alias `spotifeur`) and updates install over each other. Without them it signs
  with the runner's debug key, which changes at every run: uninstall before installing another build.
  Locally: `SPOTIFEUR_KEYSTORE=/path/key.jks SPOTIFEUR_KEYSTORE_PASSWORD=… ./gradlew …`.
- Updates: `-PupdateRepository=owner/repo` makes the updater follow a fork's releases;
  `-PdisableUpdater=true` turns it off. The original repository's releases are signed with another key
  and would not install over a fork's build.
- The standard edition with the engine needs the APKM (`native-runtime/README.md`).

## Testing

### Desktop Head Unit (DHU)

1. Android Studio → SDK Manager → SDK Tools → "Android Auto Desktop Head Unit Emulator".
2. On the phone: Android Auto settings → tap the version ten times → ⋮ → Developer settings → enable
   **Unknown sources**; then ⋮ → **Start head unit server**.
3. Connect the phone with USB debugging, then run `scripts/dhu.sh` (it forwards `tcp:5277` and starts
   `desktop-head-unit`).
4. Cold starts, as Google asks: `scripts/dhu.sh --cold` force-stops the app first (the service starts
   before any activity); `scripts/dhu.sh --clear` also clears its data (no session: the root asks to
   sign in on the phone). Repeat with and without a Spotify account.

### Media Controller Test

Google's [Media Controller Test](https://github.com/googlesamples/android-media-controller) connects to
debug builds: it shows the session, the browse tree, the custom actions and the queue.

### Unknown sources in a real car

Android Auto only lists sideloaded media apps with **Unknown sources** on (step 2 above). If Spotifeur
does not appear in the car's launcher, check that setting, then customise the launcher.

### Car checklist

Launcher icon · covers in every tab · a long playlist with the phone locked past track 120 · shuffle ·
a like in the car shown on the phone · search · voice · a tunnel or an area without coverage · an
incoming call · navigation prompts · disconnect and reconnect with resumption · offline mode.

## Validation

| Part | How it is checked |
| --- | --- |
| Media IDs, browse tree (limits, groups, styles, tab merge), artwork allow list and framing, voice rules, queue arithmetic (window, refill, repeat all, shuffle with the user's queue), queue snapshots | JVM unit tests |
| Compilation of both editions, lint (Android Auto lint checks included) | CI |
| Behaviour in the DHU, in a car, with the real services | Not yet: see the checklist |

## Known limitations

- Voice routing by the assistant is best effort for a sideloaded app.
- Radios need a Spotify account; YouTube Music tracks end their queue without one.
- "Recently played" lists collections played from the car and recent tracks of the history: the phone
  does not record which collection a track was played from.
- Android Auto shows its own player layout; only the buttons and metadata are Spotifeur's.
