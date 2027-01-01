# Airport Weather Bot

A Telegram bot that turns METAR (current observation) and TAF (forecast) reports into plain language.

Live bot: [AirportWeatherBot](https://t.me/AirportWeatherBot)

## Usage

Send the bot a 3-letter IATA or 4-letter ICAO airport code in a private chat to get the observation and the forecast.

| Command | What you get |
|---------|--------------|
| `/metar <code>` or `/m <code>` | current observation |
| `/taf <code>` or `/t <code>` | forecast |
| `/start`, `/help` | short help |

Inline mode works in any chat: `@AirportWeatherBot <code>` offers the observation, the forecast or both.

The button under a report switches between the decoded and the raw text.

Sent reports update themselves for 24 hours when a newer METAR or TAF is published (checked every 5 minutes). Only the
latest message per chat, airport and kind of report is updated; messages sent through inline mode are updated one by one.
The list is kept in memory: after a restart, or after the 24 hours, pressing the button under a message resumes its updates.

Inline mode needs `/setinline` in @BotFather. Updating inline messages also needs `/setinlinefeedback` set to 100%;
without it, their updates start with the first button press.

The bot answers in Russian to users whose Telegram language is Russian, and in English to everyone else.

Times are shown in the airport's local time. Airports missing from the bundled list are still looked up by ICAO code,
with times in UTC.

## Running

Requires JDK 27.

```
./gradlew build
```

The image is built with Jib and pushed to `ghcr.io/centralhardware/airportweatherbot` by GitHub Actions, which adds a
`HEALTHCHECK` on top (see `Dockerfile`). The bot uses long polling and needs no database and no public port;
`/health` on port 8081 is used by the container health check only.

### Environment variables

| Variable | Description |
|----------|-------------|
| `BOT_TOKEN` | Telegram bot token, required |
| `CLICKHOUSE_JDBC_URL` | optional, enables request logging to ClickHouse |
| `DEBUG` | optional, `true` for debug logging |
| `HEALTHCHECK_PORT` | optional, defaults to `8081` |

## Data and libraries

- Weather reports: [Aviation Weather Center data API](https://aviationweather.gov/data/api/)
- Airport list: [mwgg/Airports](https://github.com/mwgg/Airports), MIT License, Copyright (c) 2014 mwgg
  (trimmed copy in `src/main/resources/airports.tsv`)
- Report parsing: [metarParser](https://github.com/mivek/metarParser)
- Telegram: [TelegramBotAPI](https://github.com/InsanusMokrassar/ktgbotapi) with
  [ktgbotapi-commons](https://github.com/centralhardware/ktgbotapi-commons)

## License

AGPL-3.0, see [LICENSE](LICENSE). The bundled airport list stays under its MIT license.
