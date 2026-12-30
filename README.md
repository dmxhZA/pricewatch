# PriceWatch

A small Android app for checking the prices of a personal list of stocks, ETFs, currency pairs and
crypto once or a few times a day. It has a watchlist, a search screen for adding assets, a detail
screen with a price chart (1D, 1W, 1M, 3M, 1Y, 5Y) and the asset's latest news headlines, and a settings screen. There is no server and
no account. Everything stays in the app's private storage on the phone: the watchlist, last known
prices and recent charts in a SQLite database, the Twelve Data API key in the same database encrypted
with a key held by the Android Keystore, and device preferences in `settings.json`.

The watchlist is split into sections: Crypto, Stocks, Indices & ETFs, and Other (forex,
commodities; shown only when used). When you add an asset you pick its section; the one that fits
the provider's instrument type ("Common Stock", "ETF", ...) is marked as suggested. Edit mode moves
an entry to another section, and moves whole sections up or down, for example ETFs to the top and
crypto to the bottom. The section order is kept in `settings.json`.

## Where prices come from

| Assets | Source | Setup |
| --- | --- | --- |
| Crypto pairs (BTC-USD, ETH-EUR, ...) | Coinbase Exchange public market data | None |
| US-listed stocks and ETFs, currency pairs | Twelve Data, free "Basic" plan | A free API key, entered in Settings |

The Twelve Data free plan allows 8 requests a minute and 800 a day, and one quote costs one
request. The app stays inside the per-minute limit by itself: a watchlist with more than six
stocks is priced in batches a minute apart, and the screen says so while it waits. Get a key at
<https://twelvedata.com/pricing> (email address only), then paste it under Settings and press
"Check key".

## Where news comes from

The detail screen lists recent headlines about the asset from one free source, chosen under
Settings → News. Neither needs an account or a key.

| Source | What it asks for |
| --- | --- |
| Yahoo Finance RSS (default) | The ticker, as Yahoo writes it: `AAPL`, `EURUSD=X`, `BTC-USD` |
| Google News RSS | A search for the asset's name and symbol |
| Don't show news | Nothing |

With Yahoo Finance, tapping a headline opens an overview page with the story's summary
from the feed and a button for the full article. Google News gives no summary, so its headlines
open the article in the browser directly.

Only the asset's symbol or name is sent. Headlines are kept in memory for 30 minutes, then fetched
again. Both are unofficial feeds: if one stops working, switch to the other in Settings.

## Offline and stored price history

Every watchlist asset's price history is stored on the phone in three tiers, so charts and the
portfolio work offline and the free APIs are asked as little as possible:

| Bars | Kept for | Used by |
| --- | --- | --- |
| 5 minutes | 7 days | 1D and 1W charts |
| 1 hour | 35 days | 1M chart |
| 1 day | as long as the asset is listed | 3M, 1Y, 5Y charts and the portfolio |

Each update only downloads bars newer than the stored ones (one request per tier on Twelve Data),
and a chart opened again soon after asks for nothing. Daily bars are downloaded in full about once
a week to pick up corrections such as splits. Removing an asset deletes its price history. Offline,
charts show the stored bars ("Offline · chart up to …"), the watchlist keeps the last prices
("Offline · prices from …"), and the portfolio uses the last exchange rates it downloaded.

The background job brings every asset's daily history up to date once a day (or as set); finer
tiers are only fetched when their chart is opened.

## Back up and restore

**Settings → Back up & restore** saves a zip file wherever you choose (the phone, Google Drive, a
USB stick) and restores one:

- **Watchlist only**: the assets, their names and sections. About 1 KB.
- **Everything**: the watchlist, the settings and the portfolio with its history.
- **Protect with a password** (optional): the data is encrypted with AES-256-GCM, with a key derived
  from the password (PBKDF2-SHA256, 600,000 rounds). Without the password nobody can open it, you
  included. Without a password the zip holds plain JSON files any unzip tool opens.

The Twelve Data API key is never included. Restoring a watchlist backup adds the assets you don't
have and removes nothing; restoring a full backup replaces the watchlist, settings and portfolio,
after showing what the backup holds. Prices and charts download again.

The format is described in [docs/data-format.md](docs/data-format.md). It is separate from the
database schema, so backups from every earlier version stay restorable.

## Portfolio

The app has two tabs along the bottom: **Watchlist** and **Portfolio**. On Portfolio, enter how
much you own of each asset (any decimal amount) to see what it is worth now and how the total has
grown. Settings stay in the top-right corner; **About** (in Settings) shows the version, the data
sources, when prices and the portfolio history were last updated, and the privacy notes.

- The total is shown in one currency chosen under Settings → Portfolio. Holdings priced in other
  currencies are converted with the European Central Bank's daily reference rates from
  [Frankfurter](https://frankfurter.dev) (free, no key).
- A background job (WorkManager) records each day's balance: once a day by default, or every 12 or
  6 hours, while the phone is online. It fetches the daily closes since its last run, at most a
  chosen number of requests at a time (1–10, default 5), so the free sources are not overused.
  **Update now** runs it right away.
- History is real: each day is recorded with the amounts held that day, so it starts when you
  first enter amounts. Holdings, their dated changes and the daily values live in the database.
- Each update costs one Twelve Data credit per stock, ETF or currency pair held (the daily-history
  request); crypto is free. Opening Portfolio or pressing **Update now** also refreshes the quotes
  of held assets that are due, at one credit each.

### Portfolio lock

**Settings → Portfolio → Lock Portfolio** asks for your fingerprint, face or phone PIN before
Portfolio shows anything. It uses Android's standard prompt (`androidx.biometric`), so there is no
separate password to remember; the phone needs a screen lock. Choose when it locks again: when you
leave the app, 1 or 5 minutes after you leave, or every time you open Portfolio. Off by default.

- Changing the setting asks for the phone's lock, so nobody else can loosen it.
- While the lock is on, Portfolio stays out of screenshots and the recent-apps preview.
- Saving an **Everything** backup and restoring a full one ask too, since both hold your portfolio.
- It locks the screen, not the data: the background job keeps recording your balance. The data is
  in the app's private storage, which Android keeps from other apps and encrypts with the phone.

## Releases

What changed in each version is in [CHANGELOG.md](CHANGELOG.md).

## Install

Copy `app/build/outputs/apk/release/app-release.apk` to the phone and open it (Android asks once
to allow installing from that source), or with the phone connected over USB:

    adb install -r app/build/outputs/apk/release/app-release.apk

Requires Android 8.0 or newer.

## Build and test

Needs JDK 17 or newer and the Android SDK (platform 36); set `JAVA_HOME` and `ANDROID_HOME`.

    ./gradlew assembleRelease      # builds the APK
    ./gradlew testDebugUnitTest    # runs the tests on this machine, no phone needed

GitHub Actions runs both for every pull request and every push to `main`
(`.github/workflows/build.yml`). That only checks that the app builds and the tests pass. The APK
it builds is unsigned and isn't kept, so release APKs come only from your machine.

Before the first build, create your signing key with `signing/generate-key.sh`. Every build is
signed with it, so a rebuilt APK installs over the previous one and keeps the watchlist. The key
and its password stay on your machine, out of git, so back them up. See `signing/README.md`.

The tests replace only the network, with responses recorded from the two real services
(`app/src/test/resources/fixtures`). `AppFlowTest` drives the real screens end to end.

## Code layout

    app/src/main/kotlin/app/pricewatch/
      data/source/   Twelve Data and Coinbase clients, request rate limiter
      data/news/     news headlines: Yahoo Finance and Google News RSS feeds, parser, cache
      data/db/       Room (SQLite) database: watchlist, quotes, charts, encrypted secrets
      data/secret/   API key encryption with the Android Keystore (AES-256-GCM)
      data/store/    in-memory stores over the database, settings.json, import of 1.1's JSON files
      data/          MarketRepository: what to refresh and when, chart cache
      ui/            watchlist, search, detail (chart), settings screens
