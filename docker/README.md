# Docker Setup

- Build the fat JAR from the project root:
  `./gradlew shadowJar`
- Create a deployment directory (or copy the contents of `docker/` into your deployment directory).
- Place the built `app.jar` (from `build/libs/GnuCashReports-1.4-all.jar`) into the directory as `app.jar`.
- Create `input/config.json` in the directory.
- Place your `.gnucash` database file into `input/` (matching the path in `input/config.json`).
- Run `docker compose up --build -d`.
- Port `8001` serves static reports on `/` and `/reports/...` while reverse-proxying `/api/*` to the persistent Ktor JSON server running inside container.
