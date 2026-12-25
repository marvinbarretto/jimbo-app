# The phone shell as a deck

Decided with Marvin on 24 Dec 2026, after a review of every `/m` page and a
three-way prototype. This is the brief the build works from. The code it
changes is the `/m` shell in `jimbo-dashboard/src/app/features/mobile/`; this
repo changes only where a native link opens a pane.

Prototype (private to Marvin): https://claude.ai/artifact/3xLToU2G7UCRTu59YWAruk
Evidence: jimbo `docs/checks/2026-12-23-which-phone-pages-does-he-open-and-does-what-is-made-reach-him.md`

## Why

- 6,200 things were made in 29 days (153 to 525 a day). The phone's Made page
  was opened 6 times in 31 days and is 10,600 px tall. What is made does not
  reach him.
- 17 pages sit in one flat More sheet. 119 of 296 page views are the Room; ten
  of the 17 have three views or fewer.
- Six pages each ask him for something (Waiting, Jimbo, Break, Teach, Review,
  Out). None knows about the others, and there is no single count.
- Input is spread over Log, Shopping, Train, Focus and the share sheet, with
  no one place to start from.

## What was decided

1. **Decks.** Home is a row of panes swiped sideways, with a tab strip above
   them. One pane per question he asks of the phone.
2. **Brief is the first pane.** It opens on what changed since he last looked.
3. **Instrument skin.** The current dark navy, cyan and amber, IBM Plex. No new
   typefaces.
4. **Each pane has its own ground.** The same navy, leaning a different way per
   pane, so he knows where he is without reading the strip. Surfaces, ink and
   accents stay the same on all of them.

| Pane | Question it answers | Ground | Built from |
|---|---|---|---|
| Brief | What changed since I looked? | `#0a141f` | new: `/api/day-story`, `/api/made`, the On you count |
| Fleet | Is the machine well? | `#08191c` | the Room (`mobile-room`), unchanged |
| You | How is my day going? | `#111428` | `/m/you` |
| Out | What could I go to? | `#1a1418` | `/m/out`, top three picks |
| Made | What was made, in threads? | `#0c1a15` | `/api/made` grouped, replacing the flat list |

The On you screen takes a warm ground, `#1a1610`.

## The five pieces, in build order

1. **Deck home.** `/m/today` becomes the deck. Panes are a CSS scroll-snap row
   (`scroll-snap-type: x mandatory`), each pane scrolling vertically by itself.
   The strip and `?pane=` follow the scroll; the last pane is remembered. Fleet
   is the existing Room component mounted as a pane.
2. **Brief.** A headline of two counts: what landed since the last visit and
   how many things want him. Under it, rows that each open a pane or On you.
   The last-visit time is kept on the phone. `/api/day-story` supplies pace,
   threads, slipping, now and next; it is on the wall today and not on the phone.
3. **On you.** One screen and one count for every queue that asks him
   something, one card at a time, grown from `/m/waiting`. The count sits on
   the nav. Each old page stays reachable; its cards also appear here.
4. **Add.** A centre button opens one sheet for every input: log food, scan,
   note, train, focus. Ordered by the hour and by where he is.
5. **Nav and All.** Footer: Home, On you, Add, Log, All. All replaces the More
   sheet with grouped sections and a search box. The back bar returns to where
   he came from, not always the Room.

Then, in this repo: widget and notification links may open a pane
(`/m/today?pane=made`), validated in `MainActivity` beside the paths it
already allows.

## What does not change

- The paths `/m/today`, `/m/log`, `/m/train`, `/m/focus`, `/m/digest`,
  `/m/break`, `/m/jimbo` and `/m/item`. Kotlin and push open them.
- Every existing page keeps its route. Nothing is deleted in this work.
- No native screens. The WebView shell stays (`mobile-shell.md` owns that).
- No light theme, no second skin.

## Built on 24 Dec 2026 (jimbo-dashboard #705 and the PR after it)

What the build settled, where it differs from the plan above:

- **A thread is the day story's thread** (`/api/day-story` `threads`: an outcome,
  what landed on it, what it lacks). Made rows carry no task or feature, so
  grouping them was not possible; the wall's threads were already the answer.
- **`/api/made` needed no change.** It takes `from=`, not `since=`, and answers
  `total`, so Brief's count is one `limit=1` read.
- **Brief first, and the remembered pane:** a link's `?pane=` wins; else the
  pane left under 30 minutes ago; else Brief. "Since you last looked" moves on
  after the same 30 minutes away.
- **On you** lists Jimbo, the hourly questions, outings to rate and Teach under
  the Waiting cards; each opens its own page to answer. Only Waiting's cards
  are answered in place. Teach has no count (its read is 460 KB).
- **Add** holds log, scan, train and focus, ordered by the hour. No note: the
  phone has no page that takes one, and where a note should go is undecided.
  Not ordered by place: the shell does not know where he is.
- **Native links:** `WidgetLinks.sanitize` already accepted
  `/m/today?pane=made`; `WidgetLinks.pane(id)` builds one. No widget or push
  uses it yet.

## Open when the build starts

- **Which inputs hurt on the go.** Unanswered. The Add sheet's order is a guess
  from page views (Log 45, scan 23, Train 10) until he says.
- **`/api/made` ignores `since=`** and caps a page at 200. Brief needs either a
  `since` filter on the API or a small counts endpoint; grouping into threads
  on the phone from 500 rows a day is the wrong place.
- **What a thread is.** The prototype groups made rows by the task or feature
  they came from. Check what `/api/made` rows carry before choosing.
- **Swipe against page gestures.** The Room's seats and any horizontal
  scroller inside a pane must not fight the pane swipe.

## How we will know it worked

Each pane change sends a `page_view` with the pane in its route, so the check
above can be run again. Two weeks after it ships, read: views of Made and Out
against 6 and 3 before, and whether On you is opened more than the six
separate pages were together (55 views in 31 days).

**Start the two weeks from the first full day after the unseen-reloads fix is
live** (jimbo-dashboard, 25 Dec 2026), not from 24 Dec. Until then a new build
reloading the app counted as a view: `/m/today` and `/m/today?pane=brief` at
23:29:33 on 24 Dec were logged six seconds after the app was closed. The
baselines (6, 3 and 55) were counted the old way, so they may be slightly high
too. A return to an app left open has never been counted, before or since.
