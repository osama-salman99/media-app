# media-app

Private media library at `media.<your domain>` — upload photos, video, and documents
from a phone, keep them as **originals** (nothing is resized or re-encoded), and browse them
grouped into named batches.

## What it does

- Uploads photos, videos and documents from a phone in resumable slices, as untouched originals.
- Groups them into named batches and shows them as a picture grid, with a full-screen viewer.
- Downloads a whole batch at once, or hands it to the phone's share sheet.
- Deletes go to a trash with Undo for 7 days.

## How it works

A Spring Boot service (Java 25) with a plain web page. There is no database: the library is a folder of
batch folders on disk. Thumbnails are made by the app itself (Java's own image decoding for photos, PDFBox
for a PDF's first page) and cached in a hidden `.thumbs` folder that is safe to delete. Every login is checked
with the sign-in service (osmosis-auth).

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
- **Everything is behind the sign-in wall.** `osmosis.auth.public-paths` is empty, so
  auth-core's default-DENY chain walls every route; only its shared exemptions
  (`/version`, `/actuator/**`, the icons) answer unauthenticated. The wall comes from
  **auth-core**.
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
<working dir>/media/<batch-slug>/<file>   # the library (MEDIA_DIR)
<working dir>/upload-tmp/parts/           # files still arriving in slices; on disk, NOT /tmp
                                           # (tmpfs is charged to the cgroup and OOM-kills the
                                           # service); left-overs go after a day
```

## Ports

| | |
|---|---|
| app | 8240 (127.0.0.1, behind a web server with TLS) |
| actuator | 8241 (127.0.0.1 only, never proxied — a real health signal for a deployer) |
| second copy | 8245 and 8246, used while a deploy switches copies so the page never goes down |

## Running it

You need Java 25. Clone with `git clone --recurse-submodules` (auth-core and version-core), or in an
existing checkout:

```bash
git submodule update --init --recursive
./gradlew clean build --parallel
BASE_DOMAIN=<your domain> java -jar build/libs/media-app-1.0.0.jar
```

Signing in needs osmosis-auth running too; its README shows how to run the sign-in and the apps on one
machine. Push to `master` → GitHub Actions builds a release.

## Settings

| Setting | Default | What it is |
|---|---|---|
| `BASE_DOMAIN` | *(required)* | Your domain; the sign-in page is `auth.<domain>`. The app holds no signing key: it asks the sign-in service about every login cookie. |
| `MEDIA_DIR` | `./media` | The library folder, relative to the working folder. |
| `OSMOSIS_AUTH_URL` | `https://auth.<domain>/` | Optional: where the sign-in page is, when it lives elsewhere. |
| `SERVER_PORT` | `8240` | The app's port. |

## Licence

MIT, see LICENSE.
