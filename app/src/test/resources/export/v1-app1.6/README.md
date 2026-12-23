Golden backup files of format version 1, from PriceWatch 1.6. Never change them: every later
version must still restore them (see docs/data-format.md, rule 5).

- `backup-all.zip`: a full backup without a password. It also holds an unknown `future.json` and
  an entry with a folder in its name, which readers must skip.
- `backup-protected.zip`: the same data, protected with the password `correct horse battery staple`.
- The `.json` files are the same data unzipped, for reading.

Both zips were written with Python's `zipfile`, `hashlib` and `cryptography`, not by the app, so
the tests check the format as documented rather than the app's own writer.
