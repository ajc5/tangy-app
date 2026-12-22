# Partial form state — resuming a half-finished survey

A survey form saves nothing until the response is submitted: closing the app, a dead
battery or a crash loses everything the user typed. Case forms do not have this problem
(they stream their response to the server on every change), which is why this feature
covers **survey forms only**.

While the user fills a survey, the player writes a small **state document** — the tangy-form
response plus the identity of the form and the user — and offers it back when the same user
reopens the same form. It is never offered for a response that was already submitted.

## Where the document lives, per launch mode

| Mode | Transport | Owner of the document | Works offline |
|---|---|---|---|
| RESPECT renders the lesson in **its own WebView** | xAPI state (`PUT/GET activities/state`) to the launcher-local endpoint the launch passed | RESPECT (`state_document`), which syncs it upstream | yes — the hop is loopback |
| RESPECT launches the **Tangerine app** | `TangyCacheBridge.putFormState` → app's private storage, **plus** the same document over RESPECT's xAPI-over-IPC state resource (launcher 1.0.50+); restore falls back to an IPC read when the device has no copy | Tangerine app, mirrored into the launcher | yes — the IPC hop is a Binder call |
| **Standalone Tangerine app** | the bridge's device store only | Tangerine app | yes |
| A release URL opened by hand in a browser | none — no store to keep it in | — | — |

**RESPECT IPC needs launcher 1.0.50+.** From that version the launcher's IPC service exposes
the xAPI state resource (`XapiResource.state`, `XapiStateResourceIpcClient`), so the app hands
each save to the launcher exactly as it does statements. Version 1.0.41 — what this app
shipped with until the 1.0.51 bump — had no `state` member at all, which is why the first
implementation could only mirror over HTTP.

The IPC call is authenticated with the launch's own `auth` parameter, verbatim: the launcher
decodes it as `Basic base64(<xapiSessionUid>:<xapiSessionAuth>)` and looks the session up in
its school database, so it must not be rewritten (a Bearer token is rejected with
`Internal Server Error`).

Every mirror is best-effort: the local copy is what restore reads, so a slow, unreachable or
older launcher can never hold up the form or lose an answer. When the launch named no IPC
package (no launcher), the save is mirrored to the lesson endpoint over plain HTTP instead.

## The document

```jsonc
{
  "v": 1,                     // document format
  "fpVersion": 1,             // fingerprint algorithm
  "formId": "…",
  "activityId": "…",          // xAPI activity the launch named
  "scopeHash": "…",           // standalone: host-derived user scope
  "fingerprint": "1-86bddb79",
  "savedAt": 1764258000000,
  "complete": false,
  "responseId": "…",          // the tangy-form response `_id`
  "response": { "items": [ … ] }   // the response handed back to tangy-form
}
```

On submit it is replaced by a **tombstone** — `complete: true`, no `response` — so
re-opening the form starts a new response instead of offering to resume a sent one. A
tombstone is used rather than deleting the document because RESPECT's upstream STATE
`DELETE` is not implemented, so a `PUT` is the only completion marker that travels.

## Two things decide whether a document may be restored

**Who it belongs to.** The key is scoped to the user, not just the form:

- launcher launches: the xAPI actor (`account.homePage#name` → `mbox` → `openid` → `name`),
- standalone: a `tangyStateScope` value = `sha256(username@serverUrl:groupId)`,
  supplied by the app shell (the player cannot see the shell's session). It travels in the
  URL **fragment** (`…/#/form/<id>?tangyStateScope=…`), never the query: the app keys a
  form's cached copy — the pinned file the Downloaded tick reports and the OkHttp entry the
  offline open reads — by the request URL, and a fragment is never sent. In the query it
  made the downloaded form and the opened form two different cache entries: the tick
  disappeared from a form that was still cached, and a downloaded form failed to open
  offline with `net::ERR_INTERNET_DISCONNECTED`.
  Only standalone opens get this scope. A RESPECT launch already supplies the xAPI actor
  (and `activity_id`) in the query; adding a scope fragment there changes the URL fragment
  RESPECT's cache keys on (`…/#/form/<id>` is what was downloaded), so opening a downloaded
  form offline became a cache miss (`only-if-cached` → 504) even though every other asset
  was cached.

**Which form version it was written against.** Survey releases carry no version id —
publishing replaces the release directory wholesale — so the version is derived from the
form itself: a fingerprint of item ids plus each input's name, type and the option values
it offers. Values are excluded (they are the answers), and items/options are sorted so
re-ordering in the editor is not treated as a new form. Any structural edit changes the
fingerprint and the old document is discarded rather than restored into a form it does not
match.

The fingerprint is taken from the **form markup**, not from the rendered form. A form item
is empty for a few hundred milliseconds while tangy-form moves its `<template>` into the
item and renders it, so reading the rendered form at that moment describes a form with no
inputs — the same form hashed one way on a load that had nothing stored and another way on
the load that found a document, which discarded every draft written by the earlier one.
The player parses the same markup through a `<template>` the browser never upgrades (so
the definition is intact) and hands that fingerprint to the service before the form is
attached.

## When it saves

| Trigger | Condition |
|---|---|
| `ITEM_SAVE` (Next / Back / go-to / item closed / form complete) | only when the form is dirty |
| **2 s after the last edit** (debounced) | dirty, and at most one write per 10 s |
| every 30 s | dirty — backstop for typing that never pauses (goes through the same floor, so a large document is not written every 30 s) |
| `pagehide` / `visibilitychange` → hidden | dirty (the WebView is torn down right after submit) |
| any save | skipped when the snapshot is identical to the last one written |

The debounce is what makes a kill-safety story possible: the moment a user stops typing is
when they are most likely to swipe the app away, and a fixed interval is always up to a full
interval behind it. Every edit re-arms the 2 s timer, so continuous typing does not write
per keystroke; a burst of edits that keeps re-arming still writes no more than once per
10 s, and the pending write is not dropped — it goes out when the interval is up.

Writes cost a full document, and in the launcher modes that is also an upload to the school
LRS. So the floor is size-aware: past 256 KB of snapshot the minimum interval becomes 60 s,
which keeps a form with photo answers at roughly the traffic the 30 s backstop produced. A
snapshot identical to the last written one is skipped outright (`change` fires on blur even
when nothing was typed).

`ITEM_SAVE` is detected by the store's `lastSaveUnixtime` moving (it is the only action
that sets it). Typing and selecting leave the form dirty and are picked up by the debounce
(or the backstop), so a form is never written per keystroke. Saves are single-flight and
coalesce: a save that arrives mid-write schedules exactly one more.

## What the user is told

The player shows one small badge, bottom centre (the same place and shape as the app's own
status toast, so the two read as one voice), and nothing else:

| State | Badge | How long |
|---|---|---|
| a write succeeded | `✓ Draft saved` | 3 s, then it fades |
| a write failed | `! Draft not saved — retrying` (red, `role="alert"`) | until a write succeeds |
| nothing saved yet / nothing changed | nothing | — |

It says *draft*, never *submitted*: the response is still unsubmitted, and blurring that
distinction invites people to close the app thinking their survey is in. A write that gets no
response at all is retried once immediately before it is reported as a failure — the launcher's
loopback server drops the odd keep-alive connection, and a red warning the user cannot act on
is worse than the retry. Further retries go through the floor, so an unreachable launcher is
not hammered.

## When it restores

The read starts as soon as the player initialises and is given a short grace window
(`FORM_STATE_RESTORE_GRACE_MS`, 400 ms) before the form paints:

| Host | Read time | What the user sees |
|---|---|---|
| Tangerine app (bridge, modes 2/3) | a few ms — a synchronous Binder call | form paints already filled |
| RESPECT-launched WebView (xAPI state, mode 1) | ~2–10 s — RESPECT validates the document against the school's remote LRS before answering | form paints empty, answers appear when the read lands |

A slow read must not cost the user their answers, so reads get `FORM_STATE_READ_TIMEOUT_MS`
(30 s) while writes keep 8 s (a write is stored locally and queued by the launcher, so it is
always quick). If the document arrives after the grace window it is applied then — unless
the user has already answered something in this session, in which case their input wins and
the stored document is ignored.

Setting the response re-dispatches the form's updates; those are the stored answers
arriving, not new ones, so they are ignored for dirty tracking and the form is not written
back immediately.

## Code map

| Behaviour | Where |
|---|---|
| Document shape, fingerprint, restore rules, scope/key | `online-survey-app/src/app/shared/_services/form-state-doc.ts` |
| Transport selection, save/restore/complete, timers | `online-survey-app/src/app/shared/_services/form-state.service.ts` |
| Host bridge detection | `online-survey-app/src/app/shared/_services/xapi-relay.ts` → `nativeFormStateStore()` |
| Player wiring (params, restore point, submit hook) | `online-survey-app/src/app/tangy-forms/tangy-forms-player/tangy-forms-player.component.ts` |
| Durable store (atomic write, per key) | `tangy-cache-plugin/android/.../FormStateStore.kt` |
| Bridge methods (device read/write, async launcher read) + endpoint mirror | `tangy-cache-plugin/android/.../TangyCachePlugin.kt` (`TangyCacheFormBridge`, `mirrorFormState`) |
| xAPI state over RESPECT IPC | `tangy-cache-plugin/android/.../XapiStateRelay.kt` |
| RESPECT client libraries | `tangy-cache-plugin/android/build.gradle` (`org.openeel.app:lib-xapi-*:1.0.51`, published from tag `1.0.51` with `publishToMavenLocal`) |
| User scope in the form URL | `www/js/views.js` → `_formStateScope()` / `_withStateScope()` |

## Known limitations

- **iOS**: the TangyCache plugin is not compiled into the iOS build, forms open in
  InAppBrowser, and there is no bridge — an app-launched form keeps no partial state there.
- **Cross-device**: a document written by the app (modes 2–3) is device-local. A RESPECT
  launch also asks the launcher for it (`requestFormState` → xAPI state) when the device has
  none, so a lesson started on another device of the same user is picked up; a plain
  standalone launch has no such source.
- **Document size**: the whole response is stored, so image/file answers make it large and
  the endpoint mirror correspondingly expensive. Acceptable for now; the alternative
  (diffs) needs the server side to merge documents.
- **A launcher caches the player it was given.** RESPECT serves release assets through its
  own cache keyed by URL, so a device keeps running the player build it fetched until that
  entry is revalidated. After deploying a new `online-survey-app` to a server, an existing
  device can still run the old bundle (the log line `[FormState] …` is missing entirely when
  it does); re-pin the publication or clear the launcher's cache (`run-as
  org.openeel.app rm -rf cache/ustad-cache cache/WebView`) to pick it up.

## Verifying it by hand

1. Standalone app → Group → form → answer an item → tap **Next** (an item save).
   `adb shell run-as org.tangerinecentral.tangerine ls files/tangy-form-state` shows one file.
2. `am force-stop` the app, reopen the same form: the answers are back.
3. Change the form on the server (add an input), sync, reopen: nothing is restored and the
   next save rewrites the document.
4. Submit a form, then reopen it: nothing is restored (tombstone).
5. RESPECT-launched WebView: in the launcher's logs the state `PUT`/`GET` go to the
   launcher-local endpoint; offline, the answers still survive a WebView restart.
