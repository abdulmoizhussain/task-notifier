# Notification Loss Investigation

Status: **FIXED (§9) — verified on an emulator. Platform behaviour measured in §10. Not yet confirmed on the Samsung device.**
Last updated: 2026-09-27

Symptom as reported: ongoing task notifications disappear from the notification
shade after the app has been left alone for some days. Reproduced only on a
Samsung SM-A175F, One UI 8.5 / Android 16 (API 36). Not yet tried on any other
device.

Evidence base: the diagnostics export
`task-notifier-diagnostics-2026-09-13-163711` — 1037 events across both app
processes, 2026-08-14 to 2026-09-13, plus `app-state.json` captured at
2026-09-13 11:37:15 UTC.

---

## 1. Findings that are solid

### 1.1 The system reaps notifications at exactly 72.00 hours

Measuring the delta between each `NOTIFICATION_POST_REQUESTED` and the next
`NOTIFICATION_DISMISSED_RECEIVED` for the same id produces a tight cluster:

| Time (UTC) | Notification id | Delta |
| --- | --- | --- |
| 08-19 19:35:44 | 4 | 72.0001 h |
| 08-19 20:28:27 | 6 | 72.0028 h |
| 08-22 19:36:02 | 4 | 72.0050 h |
| 08-26 07:06:13 | 4 | 72.0067 h |
| 08-26 07:06:13 | 6 | 72.0067 h |
| 08-29 15:39:01 | 4 | 72.0039 h |
| 09-03 15:28:01 | 6 | 72.0000 h |
| 09-03 15:28:08 | 4 | 72.0000 h |
| 09-03 14:26:01 | 11 | 72.0260 h |

Sub-second accuracy over multiple independent notifications is not chance. The
platform (or One UI) cancels an app notification exactly three days after it is
posted.

**This 72 h reap is not itself the bug.** The delete intent *does* fire,
`NotificationDismissedBroadcastReceiver` *does* run, and the app *does* re-post.
The clock then restarts, so a healthy notification simply cycles every 3 days.
The user never sees a gap.

This does explain why the symptom takes days to appear: nothing at all happens
to a notification during its first 72 hours.

### 1.2 Two notifications died permanently on 2026-09-03 at 17:37

Notification ids 4 and 6 were posted at 09-03 17:37:25 and 17:37:31 and then
produced **no 72 h reap and no further event of any kind for 10 days**, until a
manual Restart on 09-13 11:37. Their tasks still had `inProgress: true`
throughout, so the app believed the notifications were up.

The absence of the 72 h reap is the key inference: a live notification
*always* produces one. No reap means the post never actually became a live
notification. This is race-free evidence — it does not depend on the unreliable
read-back described in §1.4.

Survival analysis over all posts old enough to judge:

| Channel | Survived (reaped at some point) | Vanished |
| --- | --- | --- |
| DEFAULT | 13 | 0 |
| SILENT | 22 | 2 |

So the silent channel is **not** inherently broken — 22 silent posts survived.
The loss is rare and situational, not systematic per channel.

### 1.3 Posting several notifications in one tight loop loses all but the last

The clearest single observation in the whole export. On 09-13 11:37:04 the
reviver loop posted three notifications in **10 milliseconds**:

```text
11:37:04.088  POST task 4   (SILENT, ongoing)
11:37:04.094  POST task 6   (SILENT, ongoing)
11:37:04.101  POST task 14  (SILENT, ongoing)
```

`app-state.json`, captured **11 seconds later**, reports:

```json
"activeNotificationIds": [14]
```

Only the last of the three survived. The same shape appears on 09-03 17:37:25,
where the reviver posted ids 4 and 6 twenty-six milliseconds apart and id 6 is
the one that vanished for ten days.

The responsible code is `TaskNotifierAndroidService.onStartCommand`, which
iterates with no spacing whatsoever:

```kotlin
tasks.forEach { task ->
    MyNotificationManager.notifySilently(...)
}
```

### 1.4 The diagnostic read-back is unreliable and has already misled

`MyNotificationManager.postAndRecord` calls `getActiveNotifications()` twice
immediately after `notify()` — once for `active`, once for
`activeNotificationIds`. Both directions of error are present in the data:

- **False negative:** 08-14 21:53:09 logged `active: false` while
  `activeNotificationIds` in the *same event* contained the id.
- **False positive risk:** on 09-13 11:37:04 all three posts read back `[]`,
  yet id 14 was demonstrably alive 11 seconds later.

Note also that successful burst posts read back correctly at gaps as small as
24 ms, so this is not a simple propagation delay — the field is just not
trustworthy. 25 of 120 posts logged `active: false`.

**Any conclusion previously drawn from the `active` field should be
re-derived.** A delayed re-check is needed before this field means anything.

---

## 2. Candidate root causes for §1.3

Ranked by how well they fit the evidence. None is yet proven; discriminating
between them needs device-level logcat, which the export does not contain.

### H1 — Rapid-succession posts are being coalesced or dropped (strongest fit)

Three posts in 10 ms, one survivor. Every confirmed vanish happens inside a
sub-100 ms burst from the reviver loop. No confirmed vanish happens to a post
that was issued in isolation.

Counter-evidence that must be explained: bursts *usually* work. 19 of 120 posts
were issued under 1 s after the previous notification op, and most survived
(08-15, 08-16, 08-23, 08-26 reviver runs all read back correctly). So a burst is
not *sufficient* on its own — something else has to be true at the same time,
which points at a rate limiter with memory of recent activity rather than a
fixed rule.

### H2 — Samsung treats repeated same-id re-posts as spam (user hypothesis)

Worth taking seriously. The two ids that died permanently are also by far the
most re-posted:

| Notification id | Total posts |
| --- | --- |
| 6 | 37 |
| 4 | 36 |
| 14 | 9 |
| 1 | 7 |
| 3 | 7 |
| others | ≤ 6 |

Ids 4 and 6 have 4× the re-post count of anything else, and they are exactly
the two that vanished. That correlation is real and should not be dismissed.

However it is **confounded**: 4 and 6 are also the longest-lived tasks, so they
accumulate re-posts simply by existing longer, and the 72 h reap/restore cycle
mechanically generates a re-post every three days. High post count may be a
consequence of longevity rather than a cause of suppression. The two can be
separated on-device by creating a long-lived task and re-posting it far more
often than the 3-day cycle requires.

Note that this hypothesis and H1 are not mutually exclusive, and One UI is known
to apply its own notification management on top of AOSP.

### H3 — Group key misuse

`keepTaskNotificationSeparate` assigns every notification a *unique* group
(`group.task.<id>`) with `setGroupSummary(false)` — i.e. every notification is a
lone group child with no summary. This is an unusual configuration and the
intent (keeping notifications un-bundled) is achievable without it. A launcher
or system UI that prunes childless/summary-less groups would produce exactly
this symptom. Cheap to test by removing the grouping.

### H4 — Restoring from inside the delete intent is racy

On 09-03 17:37:31 a restore was posted 2 seconds after the delete intent for the
same id. Re-posting an id while the system is still tearing the same id down is
a plausible way to have the new post swallowed by the in-flight cancel. This
would explain the 09-03 id 4 loss but not the id 6 loss in the same window, so
it is at best a contributing factor.

### H5 — Samsung deep-sleep / force-stop

Initially attractive given the multi-day timescale, but the data argues against
it as the primary cause. Only one reboot occurs in the whole period
(`elapsedRealtime` resets at 08-23 07:05:48), the boot receiver fired correctly
and revived notifications, and the 72 h reap continued to fire delete intents
throughout — which a force-stopped app would not receive. Demoted, not
eliminated.

---

## 3. Why loss is permanent once it happens

Independent of which hypothesis above is correct, a dropped post is never
noticed or retried. The reviver in `TaskNotifierAndroidService` runs only on:

- app launch,
- `BOOT_COMPLETED` / time / timezone change (`OnBootReceiver`), and
- an explicit **Restart** tap.

There is **no periodic self-heal**, and nothing ever compares
`getActiveNotifications()` against the set of tasks with `inProgress = true`.
The 09-03 → 09-13 gap contains only two events. Tasks 4 and 6 sat with
`inProgress: true` and no notification for ten days, and only the user's manual
Restart surfaced it.

This is why the symptom presents as "notifications disappear after a few days"
rather than "notifications flicker".

---

## 4. Unrelated defects noticed while investigating

Logged here so they are not lost; neither is believed to cause the main symptom.

- **Notification id 0 exists.** `activeNotificationIds` repeatedly contains `0`,
  but Room ids start at 1 and no task has id 0. The very first event in the log
  is `NOTIFY_NOW_CLICKED` with `taskId: 0`. Separately,
  `NotificationDismissedBroadcastReceiver` bails on `taskId < 1`, so an id 0
  notification could never be restored even in principle.

- **`AppStartup.createNotificationChannels()` configures the wrong channel.**
  After creating `silentChannel`, the lockscreen visibility, vibration and sound
  calls are all applied to `channel` (the default channel) instead of
  `silentChannel`. The `setSound(null, null)` call also happens *after*
  `createNotificationChannel(channel)`, so it is a no-op on an already-created
  channel. `app-state.json` confirms the channels ended up at importance 4 and
  2, so the visible damage is limited — but the code does not do what it reads
  as doing.

---

## 5. What would settle it

The export cannot discriminate between H1, H2 and H3, because it contains no
platform-side information. To close this out:

1. Fix the read-back instrumentation first (delayed re-check), so that
   "did this post land" becomes a trustworthy signal rather than a coin flip.
2. Capture `logcat` from the device around a reviver run.
   `NotificationManagerService` logs its own reasons for dropping or rate
   limiting a post, which would confirm or kill H1 immediately.
3. On an API 36 emulator, post N notifications in a tight loop and check
   `getActiveNotifications()` after a delay, varying only the inter-post gap.
   This isolates H1 from H2 cleanly.
4. Separately, re-post a single id far more often than the 3-day cycle requires
   to test H2 without the longevity confound.

Note that an emulator cannot reproduce One UI's own notification management, so
it can validate the *mechanics* of a fix but cannot confirm the root cause.

---

## 6. Instrumentation added 2026-09-20

The diagnostics were rebuilt around the gaps above. New and changed events:

| Event | Purpose |
| --- | --- |
| `NOTIFICATION_POST_REQUESTED` | now carries burst context (`millisSincePreviousPost`, `postsInLastSecond`, `postsInLastMinute`, `postsOfThisIdInProcess`, `postSequence`), the `group` key, and full device/channel state at post time |
| `NOTIFICATION_POST_RESULT` | `active` and `activeNotificationIds` now come from **one** snapshot, so the event can no longer contradict itself |
| `NOTIFICATION_POST_VERIFIED` / `NOTIFICATION_POST_LOST` | re-check 2.5 s after posting — this is the event that finally distinguishes "dropped" from "not surfaced yet" |
| `NOTIFICATION_RECONCILE` | on every reviver wake-up, expected ids vs actual ids, with `missingIds` |
| `NOTIFICATION_DISMISSED_RECEIVED` | now carries `ageMillis` / `ageHours`, so the 72 h reap is visible directly instead of being derived |

Device state captured at post time: `notificationsEnabled`, per-channel importance
and blocked flags, `currentInterruptionFilter`, `powerSaveMode`,
`deviceIdleMode`, `ignoringBatteryOptimizations`, `appStandbyBucket`.

`app-state.json` gained `missingNotificationIds`, `activeNotificationDetail`
(with each notification's `postTime` and age), `targetSdk`,
`canScheduleExactAlarms`, and the same environment block.

**Search `NOTIFICATION_POST_LOST` first in any future export.**

### 6.1 The symptom reproduced on an emulator immediately

On a clean API 37 emulator, tapping **Restart Service** made the reviver post
8 notifications in 150 ms. All 8 logged `NOTIFICATION_POST_LOST` 2.5 s later,
with `activeNotificationIds: []`, while `notificationsEnabled` was `true` and
neither channel was blocked.

A single **Notify Now** post 54 s later, with `postsInLastSecond: 1`, logged
`NOTIFICATION_POST_VERIFIED` with `activeNotificationIds: [113]`.

This is a much stronger result than expected — the loss is not One UI specific
and does not need days to appear. It is directly reproducible.

**Caveat before treating H1 as proven:** in this particular run the two cases
differ in *two* ways, not one. The 8 lost posts were all on the SILENT channel
via `notifySilently`; the surviving post was on the DEFAULT channel via
`notify`. Channel and burst are therefore confounded. The clean experiment is to
post on one channel only, varying nothing but the inter-post gap.

---

## 7. Spacing fix applied 2026-09-20 — did NOT work

`TaskNotifierAndroidService` was restructured so the reviver posts with a gap
between notifications (400 ms for 8 tasks, budget-capped) and runs off the main
thread, since the old `runBlocking` loop could not absorb delays without ANR
risk.

**Result: the symptom is unchanged.** On the same emulator, the reviver posted
8 notifications spaced 400 ms apart over ~3 seconds, and all 8 still logged
`NOTIFICATION_POST_LOST`. `REVIVER_SPACING_CHOSEN` confirms the spacing was
actually applied.

**This substantially weakens H1.** Inter-post spacing is not the discriminator,
at least not at 400 ms. The confound flagged in §6.1 was the real signal: the
lost posts and the surviving post differed by *channel*, not by timing.

### 7.1 New evidence: the SILENT channel never receives a notification

`dumpsys notification` on the emulator, after both experiments:

```text
NotificationChannel{mId='NOTIFICATION_CHANNEL_DEFAULT', mImportance=4,
                    mLastNotificationUpdateTimeMs=1789910208689, mDeleted=false}
NotificationChannel{mId='NOTIFICATION_CHANNEL_SILENT',  mImportance=2,
                    mLastNotificationUpdateTimeMs=0,     mDeleted=false}
```

App importance is `DEFAULT`, neither channel is blocked or deleted, and
`notificationsEnabled` was `true` throughout. Yet the silent channel's
`mLastNotificationUpdateTimeMs` is **0** — the platform has never recorded a
successful post on it, while the default channel has.

So the failure tracks `notifySilently` / the silent channel, not posting rate.

Candidate mechanisms now worth investigating, in place of H1:

- `NotificationCompat.Builder.setSilent(true)` on a notification that is also a
  *group child with no summary* (`setGroup(...)` + `setGroupSummary(false)`).
  This combination drives group alert behaviour and interacts with grouping in
  ways worth isolating — note this overlaps with **H3**, which now looks more
  promising than it did.
- The silent channel's `IMPORTANCE_LOW` (2) combined with `setOngoing(true)`.
- `setWhen(task.dateTime)` — the reviver stamps a timestamp that is often weeks
  old, whereas the surviving Notify Now post used the current time. Untested.

### 7.2 Status of the spacing change

**Reverted on 2026-09-27** and never committed. It did not fix the reported bug,
and it also appeared to disturb behaviour that had been working — unsurprising,
since it moved the reviver off the main thread and handed ownership of
`stopSelfResult` to a coroutine, which changes service lifecycle timing.

`TaskNotifierAndroidService` is therefore back to its state in commit `057b373`.
All the diagnostics added on 2026-09-20 (§6) are committed and remain in place;
the only logging lost with the revert was `REVIVER_SPACING_CHOSEN`, which
reported the spacing value and is meaningless without the spacing behaviour.

The lesson worth keeping: the reviver still posts in a tight, unspaced loop, and
that is fine — §8 shows spacing was never the problem.

---

## 8. ROOT CAUSE CONFIRMED — Android ignores notifications with an old `when`

Captured from `logcat` during a Restart Service run on the API 37 emulator:

```text
D NotificationService: Ignored enqueue for old 1786745280000 notification
                       0|io.github.abdulmoizhussain.tasknotifier|106|null|10228
D NotificationService: Ignored enqueue for old 1786745340000 notification
                       0|io.github.abdulmoizhussain.tasknotifier|113|null|10228
```

One line per lost notification, eight for eight. The platform states plainly
that it **ignored the enqueue because the notification is old**, and the number
it prints is exactly the value passed to `setWhen`.

`MyNotificationManager.notifySilently` is called with the task's scheduled time:

```kotlin
MyNotificationManager.notifySilently(
    context, task.id,
    Globals.createTitleForTask(task.dateTime, task.sentCount),
    task.description,
    task.dateTime,   // <-- becomes setWhen(...)
    true,
)
```

For a reminder whose `dateTime` is weeks or months in the past, the post is
dropped outright. `notify()` is unaffected only because its callers pass the
current time.

### 8.1 This explains every observation

| Observation | Explanation |
| --- | --- |
| Symptom appears "after a few days" | The notification's `when` has to age past the platform's cutoff first |
| Ids 4 and 6 died permanently, newer ids did not | Their `dateTime` (2026-08-13) was the oldest in the database |
| The 72 h restore cycle worked, then stopped forever | Each restore re-posts the **same** old `when`; once past the cutoff, every restore is ignored |
| Notify Now always works | It passes `System.currentTimeMillis()` |
| Swipe-to-reappear broken | `NotificationDismissedBroadcastReceiver` passes `task.dateTime` |
| Restart Service broken | The reviver passes `task.dateTime` |
| 22 silent posts survived on the device | Those were posted while their `when` was still recent enough |

### 8.2 Hypotheses now closed

- **H1 (burst / rate limiting)** — refuted. 400 ms spacing changed nothing (§7).
- **H2 (same-id re-post spam)** — refuted as a cause. The correlation with ids 4
  and 6 was real but incidental: they had both the most re-posts *and* the
  oldest `dateTime`. The age of `when`, not the repetition, is what mattered.
- **H3 (group key)** — refuted. `notify()` applies the identical grouping and
  works.
- **H4 (delete-intent race)** — not needed.
- **H5 (deep sleep / force-stop)** — not needed.
- **Silent channel** (§7.1) — refuted. Posting the same path on the DEFAULT
  channel still failed. The `mLastNotificationUpdateTimeMs=0` reading was a
  *consequence* of every silent post being ignored, not a cause.

### 8.3 Direction for the fix

Do not pass a historical timestamp to `setWhen`. The scheduled time is already
shown to the user by `Globals.createTitleForTask`, which formats
`task.dateTime` into the notification title, so `when` is not carrying unique
information.

Open question before implementing: the notification's displayed timestamp and
its sort position in the shade both come from `when`, so changing it is a
user-visible change and should be a deliberate choice.

The exact cutoff the platform applies was not measured. It is worth determining
if any behaviour is to depend on it, though the fix does not require knowing it.

---

## 9. Fix applied 2026-09-27

`MyNotificationManager` now routes every `setWhen` value through `safeWhen()`,
which substitutes the current time when the requested timestamp is more than
60 seconds in the past. Applied centrally, so all three affected paths are
covered by one change:

| Path | Previously passed | Effect |
| --- | --- | --- |
| Swipe-to-reappear (`NotificationDismissedBroadcastReceiver`) | `task.dateTime` | restore always dropped for older reminders |
| Restart Service reviver (`TaskNotifierAndroidService`) | `task.dateTime` | same |
| Fired alarm (`SendNotificationBroadcastReceiver`) | `task.dateTime` | dropped whenever the alarm ran late |
| Notify Now (`ActivityAddTask`) | `System.currentTimeMillis()` | was never affected — this is why it always worked |

No other behaviour was changed. The reviver still posts in its original tight
loop, since §7 established spacing was never relevant.

### 9.1 Verification

Reproduced the failure, applied the fix, re-ran the same steps.

Before — swipe a notification:

```text
NOTIFICATION_DISMISSED_RECEIVED   task=112
DISMISSED_NOTIFICATION_RESTORING  task=112
NOTIFICATION_POST_REQUESTED       task=112  whenMillis=1786745340000
NotificationService: Ignored enqueue for old 1786745340000 notification ...|112|
NOTIFICATION_POST_LOST            task=112  activeNotificationIds=[]
```

After:

```text
NOTIFICATION_DISMISSED_RECEIVED   task=113
DISMISSED_NOTIFICATION_RESTORING  task=113
NOTIFICATION_POST_REQUESTED       task=113  whenMillis=1790502829143   <- now
NOTIFICATION_POST_RESULT          task=113  active=[110,111,112,113,106,107,108,109,1]
NOTIFICATION_POST_VERIFIED        task=113  still alive 2.5 s later
```

No `Ignored enqueue` line in logcat. Restart Service also now restores all eight
in-progress notifications, and the silent channel receives notifications for the
first time in any of these experiments.

### 9.2 Open points

- Only verified on an API 37 emulator. One UI 8.5 may apply a different cutoff,
  so confirmation on the Samsung is still needed.
- The platform's actual cutoff was never measured; the 60-second grace is
  deliberately far below any plausible threshold rather than tuned to it.
- The notification's shade timestamp and sort position now reflect the re-post
  time rather than the scheduled time for older reminders. The scheduled time is
  still visible because `Globals.createTitleForTask` puts it in the title.
- §4's unrelated defects (phantom notification id 0, `AppStartup` configuring
  the wrong channel object) are still open.

---

## 10. What `setWhen` actually does now

Researched 2026-09-27, because the behaviour in §8 looked like an undocumented
platform change. It is.

### 10.1 The API documentation never mentions it

Checked directly against the framework sources installed on this machine
(`Android/Sdk/sources/android-{30,33,35,36.1,37.0}`). The `setWhen` javadoc is
unchanged in substance across all of them, and in API 35+ it actually got
*shorter* — it lost the "for apps targeting N and above, this time is not shown
by default" clause:

```java
/**
 * Add a timestamp pertaining to the notification (usually the time the event occurred).
 * @see Notification#when
 */
```

Neither `setWhen` nor the `Notification.when` field javadoc mentions age-based
rejection anywhere through API 37. Android 16's
[Behavior changes: all apps](https://developer.android.com/about/versions/16/behavior-changes-all)
does not mention it either.

Worse, the `Notification.when` javadoc still positively recommends the pattern
that now fails:

> Indefinite events should be timestamped according to when the activity began.
> Notification of a completed file download should be stamped when the download
> finished.

Stamping a notification with a historical event time is what the documentation
tells you to do, and is exactly what this app did.

### 10.2 When the enforcement appeared

The platform log string is:

```text
Ignored enqueue for old <when> notification <key>
```

The `NotificationManagerService.java` sources shipped with API 30, 31 and 33
contain only `"Ignored enqueue for snoozed notification"` — the `old` variant is
absent from all three. So the check was added **after API 33**. Google stopped
shipping that file in the SDK sources from API 34 onward, so the current
condition and its constant cannot be read locally.

Press reporting attributes it to Android 15 QPR1 Beta 2, with a two-week cutoff.
[Android Authority](https://www.androidauthority.com/android-15-qpr1-old-notifications-3483958/)
originally described it as suppressing *alerts* (no sound or vibration);
[Android Police](https://www.androidpolice.com/android-16-takes-a-hard-stance-against-notification-overload/)
described Android 16 as blocking such notifications.

Our measurements show it is a **hard drop**, not silencing: the notification
never reaches the shade, never appears in `getActiveNotifications()`, and no
delete intent ever fires.

### 10.3 Measured threshold

Measured with `WhenProbeReceiver` (§10.5) on an API 37 emulator, posting one
notification per age and checking which survived:

| Age of `when` | Accepted |
| --- | --- |
| now, 1 d, 7 d, 12 d, 13.00 d, 13.50 d, 13.90 d | yes |
| 14.00 d, 14.10 d, 14.50 d, 15 d, 16 d, 18 d, 20 d, 21 d, 22 d, 23 d, 24 d, 25 d, 28 d, 30 d, 45 d | **no** |

**The cutoff is exactly 14 days.** Re-running on the silent channel with
`ongoing = true` — the exact configuration of the notifications that were being
lost — produced an identical boundary, confirming that channel, importance and
the ongoing flag are all irrelevant. Only the age of `when` matters.

### 10.4 The Samsung device does not match AOSP

Recomputing the age of `when` at each accept/reject in the 2026-09 export gives
a different boundary on One UI 8.5 / API 36:

| Post | Age of `when` | Outcome |
| --- | --- | --- |
| 08-23 07:05 | 12.34 d | accepted |
| 08-26 15:38 | 15.70 d | accepted |
| 08-31 15:28 | 20.69 d | accepted |
| 09-03 17:37 | 23.77 d | **rejected** |

Each "accepted" row is backed by a delete intent firing 72 h later, which only
happens for a notification that was genuinely live. A 15.70 d and a 20.69 d post
were therefore accepted on the device, where AOSP would have rejected both.

So One UI 8.5 applies a **longer** threshold than AOSP's 14 days, somewhere in
`(20.69, 23.77]` days — plausibly three weeks. Do not assume 14 days is
universal, and do not design against any specific value.

### 10.5 The measurement tool

`app/src/debug/java/.../debugprobe/WhenProbeReceiver.kt`, with
`app/src/debug/AndroidManifest.xml`. Both live in the **debug source set only**,
so neither can reach a release build.

```bash
adb shell am broadcast -n io.github.abdulmoizhussain.tasknotifier/.debugprobe.WhenProbeReceiver
```

Optional: `--es channel silent`, `--ez ongoing true`. Results print as a table
under logcat tag `WhenProbe` and are recorded as a `WHEN_PROBE_RESULT`
diagnostic event. It calls `NotificationManager.notify` directly, bypassing
`MyNotificationManager.safeWhen`, which would otherwise clamp the values being
measured. Probe notification ids start at 900001 and are all cancelled before it
finishes.

**This is temporary.** Delete both files when the measurement is no longer
wanted.

### 10.6 Consequences for this app

- `when` is no longer a display hint. It is an input the platform validates and
  will reject the entire post over, silently, with no exception and no callback.
- Only the past is policed. A future `when` remains explicitly endorsed by the
  javadoc ("Notification of an upcoming meeting should be stamped with the time
  the meeting will begin (that is, in the future)"), so scheduling ahead is safe.
- The 60-second grace in `safeWhen` (§9) is far below both the AOSP 14-day cutoff
  and the device's longer one, so it is safe against either, and against a
  future tightening.

---

## Related

- [AlarmManager reliability analysis](ALARM_MANAGER_RELIABILITY_ANALYSIS.md) —
  covers the scheduling side of the same pipeline.
- [Project and target SDK analysis](ANALYSIS.md) — the app still targets SDK 30,
  which affects which notification behaviours apply.
