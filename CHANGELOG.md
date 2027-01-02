# Changelog

All notable changes to NepTune (formerly OpenTune) are recorded here, in the style of
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/). The project follows
[Semantic Versioning](https://semver.org/): a `feat`/`fix`/`!`-tagged commit on `main` decides
the next `vX.Y.Z` on its own (`scripts/next-version.sh`), and the Android release workflow fills
this file's `[Unreleased]` section from the commits since the last release when no one already
wrote one (`scripts/gen-changelog-notes.sh`), then moves it into that version's own dated section
(`scripts/semver-tag.sh`).

## [Unreleased]

- A song played from Search no longer ends up alone in the queue. Similar songs follow it even when Repeat was left on
  from before, and when its radio has nothing for it, songs by its artist or ones you play most do instead.
- Podcasts and audiobooks have a speed of their own, kept for each show and book. Speeding one up no longer speeds up
  the songs after it, and Remix's speed and pitch no longer change speech.
- Your listening history isn't cut at 10,000 plays any more. From here on older plays are kept, and All time in
  Replay and Wrapped, smart playlists and backups count them. Plays already dropped can't be brought back.

## [1.14.1] - 2027-01-01

- Shuffling a long playlist the first time it's opened takes in all of it. It starts at once as before, and the songs
  still loading are mixed in when they arrive; Play gets them too.

## [1.14.0] - 2027-01-01

- Shuffle no longer keeps opening on the songs you play most. Settings has Shuffle order, under Playback: Balanced
  (the new default) gives every song its turn, or choose Unplayed first, Favourites first, Forgotten favourites or
  Random.
- "Notify me about friends" has moved from the Friends page to Settings, under Account & integrations.
- Search finds videos too: they're in All and in what shows as you type, not only under Videos, and a playlist's
  Add songs has them under the songs. Add one like any song, and it plays as audio.
- A search for Songs goes on loading more as you scroll, instead of ending after the first page.

## [1.13.6] - 2026-12-31

- Hear of a new version the moment it's out: Settings has "Notify me the moment it's out". It's on already if you
  turned on notifications about friends.
- Updates are harder to miss: tapping the notification opens the update straight away, and one you said Not now to
  is offered again after three days. They're still up to you.

## [1.13.5] - 2026-12-31

- New versions are noticed sooner: within about a quarter of an hour while NepTune is open, and about an hour while
  it's closed, instead of twice a day.
- Updating no longer fails with a missing file when GitHub is limiting how often it can be asked.

## [1.13.4] - 2026-12-31

- Get told when a friend adds you, asks for your card or sends theirs, even with NepTune closed. Turn it on in
  Friends. Google only carries a signal that something came, never who or what.
- Online backup: an encrypted copy of your library, history and settings that you can bring to a new phone
  with a recovery code. Only the code opens it, so keep it safe. It's in Settings, under Backup and restore, and off
  until you turn it on.
- Sharing a playlist made in NepTune sends one short link in place of a long list. It opens in the app to play or
  save, and shows its songs in a browser for friends without it.
- Adding friends and answering them is quicker and more reliable.

## [1.13.3] - 2026-12-31

- Friend links are short now. Send link makes one that fits on a line or two and works for about a month.
  Your card is encrypted on your phone first, and the key is only in the link, so NepTune's server can't
  read it. Without a connection you get the long link, as before.

## [1.13.2] - 2026-12-31

- Friends is simpler: two lists instead of three. Friends are people you've both shared cards with, and
  Pending is everyone else, saying who added whom and what to tap next.

## [1.13.1] - 2026-12-31

- Friends: see who added you. When someone scans your Taste Match code you find them under Followers and
  can follow them back, and either of you can share your card, or send it again, whenever you like.
- Friends, Followers and Following each have their own tab, with what's known of anything you sent:
  waiting to send, sent, delivered or requested. You can unfollow, remove a follower or block someone.
- Adding someone now sends them your name, so they know who it was. NepTune shows you the name before the
  first time it's sent. Your artists, genres and songs still go to someone only when you tap Share.
- Podcasts and audiobooks no longer crash when you retry after an error, and casting, Telegram music and
  lyric videos give up with an error when something stops answering, rather than waiting for good.

## [1.13.0] - 2026-12-31

- Friends: when a friend scans your Taste Match code they can share theirs back, so you both see the
  match. Everyone you've matched with is in Library › Friends.
- Phone backup works with downloads: Android's own backup skipped the whole app once a few songs were
  downloaded. Now your history, playlists, likes, friends and settings come back after a reinstall.
- Updates take fewer taps: on Android 12 and newer, once NepTune has updated itself, later updates go
  in without Android asking again, and a notification says when it's done.
- The app no longer stops working for being a few versions behind; only a critical update is required.

## [1.12.0] - 2026-12-31

- One place for codes: scan a friend's Taste Match, a room, a channel or a TV with the same camera,
  from Search, the account menu, Taste Match or Listen together, and flip it to show your own.

## [1.11.0] - 2026-12-31

- Taste Match: scan a friend's code, or open their link, to see how close your tastes are and play
  a blend of both.
- Pace mode: songs that keep step with your walk or run, by your phone's step counter or a pace you set.

## [1.10.0] - 2026-12-31

- feat: Listen together is easier to find and to follow
- fix: channel invites share one tappable web link

## [1.9.0] - 2026-12-30

- NepTune has a new home on GitHub: updates and links now come from there.
- No usage counting: the app no longer reports installs or plays.
- Home, links and audio sources no longer depend on a remote server.
- Add-ons come only from the links you add yourself.
- Backup and restore has its own page in Settings, asks before replacing anything, and now covers
  podcasts, followed artists and radio stations.
- Signed with a new key: uninstall an older copy before installing this one.

## [1.8.0] - 2026-12-30

- Listen together sounds better: every phone plays its own stream, untouched.
- Hosts can let one person control playback, make someone else host, manage the queue and stop
  guests adding songs.
- Room calls: see who's in, mute people, keep talking with the screen off. The music dims only
  while someone speaks.
- A phone call no longer skips the song that was playing.
- Smart shuffle adds songs at random places, not after every fourth.

## [1.7.0] - 2026-12-29

- Add songs test: scroll to the row, now below the new sections
- Add songs: leave out songs already in the list, more recommendations, Discover section
- Add songs: suggestions, previews and recommended songs
- fix: pause for phone calls, so songs don't play on unheard through them

## [1.6.0] - 2026-12-24

- Add channels to Listen together
- Add host handover to Listen together rooms
- Add songs from inside a Listen together room

## [1.5.0] - 2026-12-24

- Add songs on playlists from the account's YouTube Music

## [1.4.0] - 2026-12-24

- Add songs: suggestions, previews and recommended songs

## [1.3.0] - 2026-12-18
- Songs tapped from a search of a playlist, Liked Music, local music or a download list now
  play the whole list from that song, in its order, instead of only the search matches.

## [1.2.1] - 2026-12-16
- Songs picked from search now play on and keep your playlist queued behind them.
- Shuffle now also mixes in earlier songs you haven't heard yet, so the last song never leaves
  an empty queue.

## Earlier releases
Prose release notes for earlier versions are kept in [docs/releases](docs/releases).
