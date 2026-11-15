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
- **The library is pictures, edge to edge.** Photos and videos show no names (the viewer
  does); documents keep theirs in the tile. One file is deleted from the viewer; renaming
  or deleting a whole batch sits behind the round button at the end of its heading.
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
