# PriceWatch export format

PriceWatch will export and import your data as one JSON file. This document is the contract for
that file. It is deliberately separate from the app's database schema: the database can change
from one version to the next, the export format changes only as described below.

## What is in a file

```json
{
  "format": "pricewatch",
  "formatVersion": 1,
  "appVersion": "1.6",
  "exportedAt": "2026-12-23T10:15:30Z",
  "watchlist": [
    { "provider": "COINBASE", "symbol": "BTC-USD", "name": "Bitcoin", "type": "CRYPTO",
      "exchange": "Coinbase", "currency": "USD", "label": null, "group": "CRYPTO" }
  ],
  "sectionOrder": ["INDICES", "STOCKS", "CRYPTO", "OTHER"],
  "settings": { "autoRefreshSeconds": 300, "newsSource": "YAHOO", "balanceCurrency": "USD",
                "balanceUpdateHours": 24, "balanceParallelism": 5 },
  "heldAssets": [ { "provider": "COINBASE", "symbol": "BTC-USD", "...": "same fields as watchlist" } ],
  "holdings": [ { "assetId": "COINBASE|BTC-USD|Coinbase", "quantity": 0.25 } ],
  "holdingChanges": [ { "assetId": "COINBASE|BTC-USD|Coinbase", "date": "2026-12-01", "quantity": 0.25 } ],
  "balanceDays": [ { "date": "2026-12-01", "assetId": "COINBASE|BTC-USD|Coinbase", "quantity": 0.25,
                     "close": 71249.6, "currency": "USD", "value": 17812.4, "valueCurrency": "USD" } ]
}
```

- **watchlist**: in display order. `group` is the section, `label` the user's own name for the entry.
- **assetId**: `PROVIDER|symbol|exchange`, the same key the app uses everywhere.
- **heldAssets**: every asset ever owned, so balance days of assets no longer listed can be read.
- Dates are ISO `yyyy-MM-dd` in the phone's time zone; instants are ISO UTC.

### Left out on purpose
- **The Twelve Data API key**: never written to a file. Enter it again after importing (an option
  to include it encrypted with a passphrase may come later, as a separate field).
- **Price history and quotes**: they are downloaded again.

## Compatibility rules

1. **Adding is not a version change.** New fields may appear in any release. Readers ignore fields
   they do not know and use defaults for fields that are missing.
2. **`formatVersion` changes only for a breaking change**: a field renamed, removed, or given a
   different meaning. Such a change needs a deliberate decision.
3. **Every earlier version stays importable.** For each `formatVersion` there is a reader that
   upgrades it to the next version, step by step (v1 → v2 → …), up to the current model. A file
   newer than the app is refused with a message to update the app.
4. **Unknown enum values** (a provider, type, section or news source from a newer app) never fail
   an import: the entry is skipped or the setting keeps its default, and the import reports it.
5. **Golden files**: every release that changes the format adds an example file to
   `app/src/test/resources/export/`, and the tests import all of them.

## Versions

| formatVersion | First app version | Changes |
|---|---|---|
| 1 | 1.6 | First version. |
