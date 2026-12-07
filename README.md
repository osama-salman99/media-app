# media-app

Private media library at **https://media.example.test** — upload photos, video, and documents
from a phone, keep them as **originals** (nothing is resized or re-encoded), and browse them
grouped into named batches.

Extracted from home-app's `/photos` page in Aug 2026 so the library is its own service rather
than a sub-page of another app.

## Behaviour worth knowing

- **On a phone the library comes first.** Files come in from the centred Add button at the
  bottom, which opens the photo picker straight away and then a sheet with the batch name, the
  chosen files and Upload; the sheet closes itself once they are up. On a wide screen the same
  panel sits in the left column instead.
- **The library is pictures, edge to edge.** On a phone there is no card around it: three
  tiles to a row across the full width, each batch headed by its name and a line with its
  files, size and day. Photos and videos show no names (the viewer does); documents keep
  theirs in the tile. One file is deleted from the viewer; the round button at the end of a
  batch's heading holds **Add files here** (name filled in, picker open), **Download all**,
  rename and delete.
- **Download all** streams the batch as one uncompressed zip (`GET /api/media/group/{slug}/zip`,
  `media:view`). The iPhone home-screen app ignores downloads, so there the page fetches the
  files and a Share button hands them to the share sheet together (up to 1 GB).
- **The viewer opens on the thumbnail** at the original's size and swaps in the original once
  it has decoded.
- **Long videos come in smaller sizes too.** A video of two minutes or more that is wider than
  720p gets a 720p and a 480p copy (HLS, made once in the background by ffmpeg at the lowest
  priority, in a systemd scope of its own capped at 900 MB and two cores; one copy of the app
  makes them, holding `.streams/.lock`). They live in `.streams/<key>/`, the key being the
  file's size and first megabyte, so a rename or move keeps them; copies whose video is gone
  for good are removed. The viewer's size button offers the original (the default), 720p, 480p
  and **Auto**, which plays the original and steps down to the copies when the film stops to
  load (one stop over 2 s, or three in 30 s), then goes back up once the connection has room.
  The choice is kept on the phone. The original is never touched.
  `GET /api/stream/{key}/...` (`media:view`) serves the lists and pieces; the player is a
  self-hosted hls.js 1.7.4 light build (`/hls.light.min.js`).
- **Pictures are cached on the phone.** The page asks for thumbnails and files with
  `?v=<time>-<size>`; with that mark the answer is `private, max-age=31536000, immutable`
  (never at Cloudflare). Safe because a file at one address never changes: uploads never
  overwrite. Without the mark the answer stays `no-store`.
- **Deletes can be undone.** A delete moves the file (or the whole batch) into a hidden
  `.trash` folder inside the library, and the message that follows has an **Undo** button
  (`POST /api/trash/{id}/restore`, needs `media:edit`). A single file goes without an
  "are you sure?"; a whole batch still asks once. Undo puts files back beside anything uploaded
  since, never over it. The trash empties itself after 7 days (checked at start-up and on every
  delete), so a delete frees its disk space a week later.
- **Everything is behind the osmosis SSO wall.** `osmosis.auth.public-paths` is empty, so
  auth-core's default-DENY chain walls every route; only its fleet-wide exemptions
  (`/version`, `/actuator/**`, the icons) answer unauthenticated. The wall comes from
  **auth-core** alone — media-app is not a crawler and no longer vendors crawler-core.
- **Who may do what.** `media:view` browses the library and opens files; `media:edit` uploads,
  renames and deletes; the page and its script need any `media:` privilege. The owner holds all of
  them. A signed-in guest without one sees a "no access" page instead of the login.
- **Uploads are explicit.** Files are staged in a removable queue and only sent when the
  **Upload** button is pressed. Files go up one at a time in 16 MB slices
  (`PUT /api/upload/{id}`), because Cloudflare refuses any request over 100 MB. A finished file
  leaves the queue; if the connection drops, pressing **Upload** again carries on from the last
  slice the server holds.
- **Nothing is ever overwritten.** A colliding filename gets a ` (2)` suffix; re-using a batch
  label merges into that batch rather than replacing it.
- **Batch labels are slugged** into a directory name, with the display spelling kept in a
  `.label` sidecar — so "Summer picnic 2" survives round-tripping.
- **Range requests are honoured** (no `Content-Length` is set, so Spring emits 206 /
  `Accept-Ranges`), which is what lets iOS Safari scrub a video instead of refusing to play it.

## Layout

```
/opt/media-app/media/<batch-slug>/<file>   # the library on the VPS
/opt/media-app/upload-tmp/parts/           # files still arriving in slices; on disk, NOT /tmp
                                           # (tmpfs is charged to the cgroup and OOM-kills the
                                           # service); left-overs go after a day
```

## Ports

| | |
|---|---|
| app | 8240 (127.0.0.1, Caddy reverse-proxies `media.example.test`) |
| actuator | 8241 (127.0.0.1 only, never proxied — gives the deployer a real health signal) |
| second copy | 8245 and 8246, used while a deploy switches copies so the page never goes down |

## Build

```bash
git submodule update --init --recursive   # auth-core
./gradlew clean build --parallel
```

Push to `master` → GitHub Actions builds a release → Deploy (deploy.example.test) installs it.
