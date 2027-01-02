# Changelog

What changed in each PriceWatch release, newest first. Releases are installed from the APK built
on this machine; see the release-local-apk skill.

## 1.7 (versionCode 8)

- **Portfolio follows your watchlist:** the amounts you own are grouped under the same sections
  (Crypto, Stocks, Indices & ETFs, Other), in the order you chose for the watchlist, with each
  asset in its watchlist place.

### Upgrading
Install over 1.6: everything stays as it is.

## 1.6 (versionCode 7)

### Works offline, with fewer requests
- Each watchlist asset's price history is stored on the phone: 5-minute bars for a week, hourly
  bars for 35 days and daily bars for as long as it's listed. Charts, prices and the portfolio show
  without a connection, with a small "Offline" note.
- Only new bars are downloaded, and a chart opened again soon after asks for nothing. The portfolio
  and the charts share the same daily bars.
- Removing an asset from the watchlist deletes its stored price history; its portfolio history
  stays.

### Back up and restore
Under **Settings → Back up & restore**:
- Save the watchlist alone (about 1 KB), or everything: watchlist, settings, and portfolio with its
  history. It's a zip file you can keep anywhere, optionally protected with a password.
- Restoring shows what the backup holds before anything changes. A watchlist backup only adds what
  is missing; a full backup replaces the watchlist, settings and portfolio.
- The Twelve Data API key and the Portfolio lock are never included: on a new phone, enter the key
  and turn the lock on again. Backups stay restorable by later versions.

### Lock Portfolio
Under **Settings → Portfolio → Lock Portfolio**:
- Asks for your fingerprint, face or phone PIN before Portfolio shows anything.
- Choose when it locks again: when you leave the app, 1 or 5 minutes after you leave, or every time
  you open Portfolio. Off by default; changing it asks for the lock.
- While it's on, Portfolio is hidden from screenshots and the recent-apps preview. While Portfolio
  is locked, saving or restoring a full backup asks for the lock too; right after you've unlocked
  it, it doesn't ask again.

### Upgrading
Install over 1.5: your watchlist, portfolio, API key and settings stay. The database is upgraded
automatically; only the old chart cache is dropped. On first use each asset's history is downloaded
once, which costs about 3 Twelve Data credits per stock, ETF or currency pair (crypto is free) and
may take a few minutes with many assets. Going back to 1.5 needs an uninstall.

## 1.5 (versionCode 6)

### New look: two tabs along the bottom
- **Watchlist** and **Portfolio** (formerly My balance) are now equal tabs at the bottom of the
  screen, always one tap away. Each keeps its place when you switch.
- **Settings** stay in the top-right corner on both tabs.
- **Edit** and the **+** button belong to the Watchlist tab. Edit mode hides the tabs while it is on.

### About page
A new page under **Settings → About PriceWatch** with:
- the version
- when prices and the portfolio history were last updated, and how often it updates in the background
- where the data comes from, with links
- the privacy notes and the disclaimer

The "Updated …" times are gone from the Watchlist and Portfolio screens; they are on About now.

### Fixes
- After changing the currency in Settings, Portfolio shows values in the new currency right away.
- An amount field no longer shows an old amount after the asset was removed and added again.

### Upgrading
Install over 1.4: everything stays as it is.

## 1.4 (versionCode 5), 2026-12-20

### New: My balance
Track what your holdings are worth over time. Open it with the new button on the watchlist.

- Enter how much you own of each asset. Decimals work with a point or a comma (0.25 BTC, 12 AAPL).
- See each holding's value, today's total, and a chart of the total over the past month, 3 months,
  year, or since you started.
- The history is real: each day is recorded with the amounts you held that day, so buying or
  selling shows up from that day on. Selling everything takes the balance to zero.
- One total in the currency you choose under **Settings → My balance** (USD by default). Holdings
  in other currencies are converted with the European Central Bank's daily rates, free and without
  a key. Changing the currency converts the recorded history too.
- The history is recorded in the background while the phone is online: once a day, or every 12 or
  6 hours. Days missed while offline are filled in later. **Update now** records it right away.
- A setting limits how many price requests an update makes at the same time (1–10, default 5),
  to go easy on the free data sources.
- Removing an asset from the watchlist, from either screen, means you hold none of it from that
  day. Its earlier history stays, and Undo brings the amount back.
- Each update costs one Twelve Data credit per stock, ETF or currency pair you hold. Crypto is
  free.

### News overview page
With Yahoo Finance chosen as the news source, tapping a headline opens a page with its summary
and a **Read the full article** button. Google News headlines still open the article directly,
since Google gives no summary.

### Reorder watchlist sections
In edit mode, each section heading has up and down arrows. Move Indices & ETFs to the top and
Crypto to the bottom, or any other order. The order is kept.

### Upgrading
Install over 1.3: your watchlist, API key and settings stay. The database is upgraded
automatically, and only new tables are added.

## 1.3 (versionCode 4), 2026-12-18
- **News headlines** on each asset's page, from Yahoo Finance (default) or Google News, chosen in
  Settings, or turned off. Both are free and need no account.

## 1.2 (versionCode 3), 2026-12-17
- The watchlist, prices and charts are stored in a SQLite database; charts are kept between
  starts.
- The Twelve Data API key is stored encrypted with a key held by the Android Keystore, instead of
  in plain text.
- Upgrading from 1.1 moves everything over automatically. You can't go back to 1.1 without
  uninstalling.

## 1.1 (versionCode 2), 2026-11-20
- The watchlist is grouped into Crypto, Stocks, Indices & ETFs, and Other.
- Builds are signed with a new personal key. An install of 1.0 has to be removed once first.
