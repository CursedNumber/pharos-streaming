# Contributing

Pull requests are welcome. For the Mac, iPhone, and iPad clients, start with
[`client/iosApp/README.md`](client/iosApp/README.md); for everything else, see
[Building from source](README.md#building-from-source).

CI checks formatting and lints, so run these before you push:

```sh
cargo fmt --all
cargo clippy --workspace --exclude compositor --all-targets -- -D warnings
```

## Licence of contributions

You keep the copyright to your work. By submitting a contribution, you agree to
license it under the project's terms: [GPL-3.0-or-later](LICENSE) **together with
the [Apple platforms exception](LICENSE-APPLE-EXCEPTION.md)**. The exception is
what allows the Apple apps to be distributed through TestFlight and the App
Store, and it only works if every contributor grants it.

Only submit code you have the right to license this way. In particular, don't copy
code from other GPL projects such as Moonlight or Sunshine: their authors have not
granted this exception to Pharos.
