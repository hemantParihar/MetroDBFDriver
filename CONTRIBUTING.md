# Contributing

## Report a bug

Open an [issue](https://github.com/hemantParihar/MetroDBFDriver/issues) with:

- the driver version (jar name) and Java version
- the connection URL and the SQL
- what you expected and what you got, with the full stack trace
- the program that made the file (dBASE, FoxPro, Clipper, Harbour)
- a small sample `.dbf` that shows the problem, if you can

Issues are public. **Remove customer names, phone numbers and other private data from sample files first.**

## Change the code

Read the [developer guide](docs/developer-guide.md) first. It explains how the code is organised, how to add things, and what needs improving.

1. Fork the repository and make a branch from `main`.
2. Keep the code compatible with Java 8 and free of dependencies.
3. Compile it:

```bash
javac --release 8 -encoding UTF-8 -d build/classes $(find src -name '*.java')
```

4. Try it on a **copy** of real files, and say in the pull request what you tested.
5. Add a line to `CHANGELOG.md`.

Contributions are accepted under the [Apache License 2.0](LICENSE).
