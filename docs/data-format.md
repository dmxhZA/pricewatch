# PriceWatch backup format

PriceWatch backs up and restores your data as one zip file. This document is the contract for that
file. It is deliberately separate from the app's database schema: the database can change from one
version to the next, the backup format changes only as described below.

## The zip

A backup is an ordinary zip (deflate compression), named like `pricewatch-all-2026-12-23.zip`.

**Without a password** it holds plain JSON files that any unzip tool opens:

| File | When | What |
|---|---|---|
| `manifest.json` | always, first | what the backup is; see below |
| `watchlist.json` | always | the watchlist and the section order |
| `settings.json` | scope `all` | the settings, never the API key |
| `portfolio.json` | scope `all` | assets ever owned, holdings, their changes and the daily values |

**With a password** it holds `manifest.json` and `data.enc`. `data.enc` is a zip of the same data
files, compressed and then encrypted, so only the manifest can be read without the password.

## manifest.json

```json
{
  "format": "pricewatch",
  "formatVersion": 1,
  "scope": "all",
  "appVersion": "1.6",
  "exportedAt": "2026-12-23T10:15:30Z",
  "files": ["watchlist.json", "settings.json", "portfolio.json"],
  "encryption": {
    "cipher": "AES-256-GCM",
    "kdf": "PBKDF2-HMAC-SHA256",
    "iterations": 600000,
    "salt": "<16 or more random bytes, base64>",
    "nonce": "<12 random bytes, base64>"
  }
}
```

- `scope` is `watchlist` or `all`. A reader that meets another value goes by the files present.
- `encryption` is absent (or null) for a backup without a password.
- Shown without the password: that it is a PriceWatch backup, its scope, the app version and date.

## Encryption

1. A 256-bit key is derived from the password (UTF-8) with PBKDF2-HMAC-SHA256, using the
   manifest's `salt` and `iterations`.
2. The inner zip is encrypted with AES-256-GCM, using that key and the manifest's `nonce`, with a
   128-bit tag. The exact bytes of `manifest.json` are the associated data, so changing the
   manifest (its scope, say) makes the backup fail to open.
3. `data.enc` is the ciphertext followed by the tag, stored without compression.

Every backup gets a new salt and nonce. A wrong password and a changed file cannot be told apart:
both fail the tag check. Readers accept up to 10,000,000 iterations, so a later version may raise
the 600,000 and older backups still open.

## The data files

```json
// watchlist.json
{
  "assets": [
    { "provider": "COINBASE", "symbol": "BTC-USD", "name": "Bitcoin", "type": "CRYPTO",
      "exchange": "Coinbase", "currency": "USD", "label": null, "group": "CRYPTO" }
  ],
  "sectionOrder": ["INDICES", "STOCKS", "CRYPTO", "OTHER"]
}

// settings.json
{ "autoRefreshSeconds": 300, "newsSource": "YAHOO", "balanceCurrency": "USD",
  "balanceUpdateHours": 24, "balanceParallelism": 5 }

// portfolio.json
{
  "heldAssets": [ { "provider": "COINBASE", "symbol": "BTC-USD", "...": "as in the watchlist" } ],
  "holdings": [ { "assetId": "COINBASE|BTC-USD|Coinbase", "quantity": 0.25 } ],
  "holdingChanges": [ { "assetId": "COINBASE|BTC-USD|Coinbase", "date": "2026-12-01", "quantity": 0.25 } ],
  "balanceDays": [ { "date": "2026-12-01", "assetId": "COINBASE|BTC-USD|Coinbase", "quantity": 0.25,
                     "close": 71249.6, "currency": "USD", "value": 17812.4, "valueCurrency": "USD",
                     "provisional": false } ]
}
```

- **assets**: in display order. `group` is the section, `label` the user's own name for the entry.
- **assetId**: `PROVIDER|symbol|exchange`, the same key the app uses everywhere.
- **heldAssets**: every asset ever owned, so the days of assets no longer listed can be read.
- **provisional**: a day recorded while it was still running; it is recorded again after restoring.
- Dates are ISO `yyyy-MM-dd` in the phone's time zone; instants are ISO UTC.

### Left out on purpose
- **The Twelve Data API key**: never written to a backup, with or without a password. Enter it
  again after restoring on a new phone.
- **Price history and quotes**: they are downloaded again.

## Restoring

- **A watchlist backup** adds the assets that are not listed and removes nothing. Onto an empty
  watchlist it also brings the section order.
- **A full backup** replaces the watchlist, the settings (not the API key) and the portfolio. The
  app shows what the backup holds and asks before replacing anything.

## Reader limits

- Only flat names are read: `manifest.json`, `data.enc` and names like `name.json`. Entries with
  folders in their names, and files the reader does not know, are skipped.
- A file appearing twice is refused.
- At most 64 entries, 32 MB per file and 64 MB in all, uncompressed (against zip bombs). Skipped
  entries count too. The app's writer keeps to the same limits, so every backup it saves can be
  restored; ten years of a 20-asset portfolio come to about 15 MB.

## Compatibility rules

1. **Adding is not a version change.** New fields and new files may appear in any release. Readers
   ignore fields and files they do not know and use defaults for fields that are missing.
2. **`formatVersion` changes only for a breaking change**: a field or file renamed, removed, or
   given a different meaning, or a new required cipher. Such a change needs a deliberate decision.
3. **Every earlier version stays restorable.** For each `formatVersion` there is a reader that
   upgrades its files to the next version, step by step (v1 → v2 → …), up to the current model. A
   backup newer than the app is refused with a message to update the app.
4. **Unknown enum values** (a provider, type, section or news source from a newer app) never fail a
   restore: the entry is skipped or the setting keeps its value, and the preview lists what was
   skipped.
5. **Golden files**: every release that changes the format adds example backups to
   `app/src/test/resources/export/`, with and without a password, and the tests restore all of
   them. The version 1 files were written with Python's `zipfile`, `hashlib` and `cryptography`,
   not by the app, so they test this document rather than the app's own writer.

## Versions

| formatVersion | First app version | Changes |
|---|---|---|
| 1 | 1.6 | First version. |
