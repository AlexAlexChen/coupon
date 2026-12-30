# Coupon Passbook

A coupon / digital-pass platform split into two Spring Boot services: a
**merchants** service where merchants create coupon templates, and a
**passbook** service where users claim, hold, and redeem those passes.
The two services communicate asynchronously through Kafka, with MySQL as
the relational store, Redis for inventory/token caching, and HBase for
high-volume pass records.

## Architecture

```
                 ┌────────────────────┐        Kafka (127.0.0.1:9092)
  Merchant ─────▶│  merchants :9527   │───────▶  template / pass events
                 │  ImoocMerchants    │                    │
                 └─────────┬──────────┘                    ▼
                           │                     ┌────────────────────┐
                           ▼                     │  passbook :9528    │◀───── User
                     MySQL `passbook`            │  Imooc-Passbook    │
                     (127.0.0.1:3306)            └──┬──────┬──────┬───┘
                                                    │      │      │
                                              MySQL │ Redis│ HBase│ (ZK 127.0.0.1:2181)
                                                    │ :6379│      │
```

| Component | Port | Notes |
|---|---|---|
| merchants service | 9527 | `spring.application.name=ImoocMerchants`, final jar `ImoocMerchants` |
| passbook service | 9528 | `spring.application.name=Imooc-Passbook`, final jar `UserPassbook` |
| MySQL | 3306 | database `passbook`, user `root` (see `.env.example`) |
| Kafka | 9092 | consumer group `passbook`, listener concurrency 4 (both services) |
| Redis | 6379 | passbook only (inventory / token cache) |
| HBase (via ZooKeeper) | 2181 | passbook only; `nodeParent=/hbase` |

## Tech stack

- **JDK 8** (required — see below)
- Spring Boot **1.5.3.RELEASE** (`spring-boot-starter-parent`), Spring MVC,
  Spring Data JPA/JDBC, Thymeleaf (passbook)
- spring-kafka **1.1.1.RELEASE**, mysql-connector-java **5.1.41**,
  spring-boot-starter-data-redis, spring-boot-starter-hbase 1.0.0.RELEASE
  (passbook), Lombok, fastjson 1.2.31
- Maven 3.x + JDK 8 (each module also has an `mvnw` wrapper script; if `.mvn/wrapper/maven-wrapper.jar` is absent, use your installed `mvn` instead of `./mvnw`)

> ⚠️ This is a 2017-era stack. It must be built and run with **JDK 8**;
> newer JDKs break Lombok / Spring Boot 1.5 reflection. Use e.g.
> `export JAVA_HOME=$(/usr/libexec/java_home -v 1.8)` on macOS, or a
> JDK 8 Docker image. MySQL 5.7 is the matching server version for
> connector 5.1.41.

## Repository layout

```
coupon/
├── merchants/     # merchant-facing service (port 9527)
│   ├── pom.xml
│   └── src/main/resources/application.yml
├── passbook/      # user-facing passbook service (port 9528)
│   ├── pom.xml
│   └── src/main/resources/application.yml
├── docker-compose.yml   # MySQL + Redis + Kafka/ZooKeeper + HBase for local dev
├── demo.sh              # full demo flow against running services
└── .env.example         # copy to .env; never commit real passwords
```

## Running locally

### Option A — demo profile (recommended for recording; no middleware)

The `demo` Spring profile replaces MySQL with in-memory H2, HBase/Redis
with in-memory service implementations (`com.imooc.passbook.demo`), and
Kafka with an HTTP ingest endpoint on passbook. The production profile
and its MySQL/Redis/Kafka/HBase wiring are unchanged. Demo state resets
on restart. This exact flow was run end to end on 2026-12-30
(create merchant → drop template → create user → inventory → claim →
my passes → redeem → second redeem fails → used passes).

```bash
# JDK 8 + Maven (macOS / Homebrew)
brew install --cask temurin@8
brew install maven
export JAVA_HOME=$(/usr/libexec/java_home -v 1.8)
java -version   # must say 1.8.x

# build both services (from the repo root)
mvn -f merchants/pom.xml -DskipTests package
mvn -f passbook/pom.xml -DskipTests package

# terminal 1 — passbook :9528
java -jar passbook/target/UserPassbook.jar --spring.profiles.active=demo
# terminal 2 — merchants :9527
java -jar merchants/target/ImoocMerchants.jar --spring.profiles.active=demo

# terminal 3 — full demo flow (发券 -> 领券 -> 核销, incl. double-redeem failure)
./demo.sh
```

Notes:

- Start passbook before dropping a template: in demo profile merchants
  POSTs the merchant record + template JSON to
  `http://localhost:9528/passbook/demo/{merchant,template}` instead of
  publishing to Kafka (override with `--coupon.demo.passbook-url=...`).
- Re-running `demo.sh` against already-running services fails at
  "create merchant" (duplicate name) / template drop (duplicate row key).
  Restart both services for a clean take.
- Claim requires `limit >= 2` (the service rejects `limit <= 1` unless
  `-1` = unlimited) and the current time inside `[start, end)`.
  `demo.sh` uses limit 100 and a yesterday..+30d window.

### Option B — full middleware stack (docker compose)

```bash
cp .env.example .env        # set MYSQL_ROOT_PASSWORD
docker compose up -d        # MySQL 3306, Redis 6379, Kafka 9092, HBase ZK 2181
set -a; source .env; set +a # SPRING_DATASOURCE_PASSWORD must match MYSQL_ROOT_PASSWORD

# one-time: create the HBase namespace/tables (pb:user/pass/passtemplate/feedback)
docker exec -i coupon-hbase hbase shell < passbook/src/main/resources/passbook.hsh

export JAVA_HOME=$(/usr/libexec/java_home -v 1.8)
mvn -f merchants/pom.xml -DskipTests package
mvn -f passbook/pom.xml -DskipTests package
java -jar passbook/target/UserPassbook.jar    # :9528
java -jar merchants/target/ImoocMerchants.jar # :9527
./demo.sh
```

The compose file publishes exactly the host ports the committed
`application.yml` files expect (`127.0.0.1:3306/6379/9092/2181`), and
`spring.jpa.hibernate.ddl-auto=update` creates the `merchants` table.
Caveats, honestly: this stack has **not** been smoke-tested end to end;
`mysql:5.7` and `harisekhon/hbase:latest` are amd64-only images (pinned
with `platform: linux/amd64`, so they run emulated on Apple Silicon),
and the HBase image/shell path in particular may need adjustment on
first run. Use Option A for recordings.

Logs: `imooc-merchants.log` / `imooc-passbook.log` in the working
directory you start each jar from.

## Configuration notes

| Setting | Default | Env override |
|---|---|---|
| Datasource URL | `jdbc:mysql://127.0.0.1:3306/passbook?autoReconnect=true` | `SPRING_DATASOURCE_URL` |
| Datasource user | `root` | `SPRING_DATASOURCE_USERNAME` |
| Datasource password | *(empty)* | `SPRING_DATASOURCE_PASSWORD` |
| Kafka bootstrap | `127.0.0.1:9092` | `SPRING_KAFKA_BOOTSTRAP_SERVERS` |
| Redis host/port | `127.0.0.1:6379` | `SPRING_REDIS_HOST` / `SPRING_REDIS_PORT` |
| HBase quorum | `127.0.0.1:2181` | `SPRING_DATA_HBASE_QUORUM` |
| HBase rootDir | `file:///tmp/hbase/root_dir` | `HBASE_ROOT_DIR` |

See `.env.example` for the full list. Never commit a real `.env`.

## Demo flow (what demo.sh does)

1. **Create a merchant** — every merchants request needs header
   `token: imooc-passbook-merchants`, otherwise HTTP 500:
   `POST http://localhost:9527/merchants/create` → `{"errorCode":0,...,"data":{"id":1}}`
2. **Drop a coupon template (发券)**: `POST /merchants/drop` with
   `{id, title, summary, desc, limit, hasToken, background, start, end}`
   (start/end = epoch millis). Real profile: published to Kafka topic
   `merchants-template`, consumed into HBase. Demo profile: HTTP ingest.
3. **Create a user**: `POST http://localhost:9528/passbook/createuser`
   with `{baseInfo:{name,age,sex}, otherInfo:{phone,address}}`.
4. **Inventory**: `GET /passbook/inventoryinfo?userId=<id>` — templates
   the user has not claimed yet.
5. **Claim (领券)**: `POST /passbook/gainpasstemplate` with
   `{userId, passTemplate:{...same object as dropped...}}` — the
   template is looked up by row key `md5("<merchantId>_<title>")`,
   limit is decremented.
6. **My passes**: `GET /passbook/userpassinfo?userId=<id>`.
7. **Redeem (核销)**: `POST /passbook/userusepass` with
   `{userId, templateId:"<md5 row key>"}`. Redeeming again returns
   `{"errorCode":-1,"errorMsg":"UserUsePass Error"}`.
8. **Used passes**: `GET /passbook/userusedpassinfo?userId=<id>`.
9. Also available: `POST /passbook/createfeedback`,
   `GET /passbook/getfeedback?userId=<id>`, and the merchant token
   upload page `GET /upload` (real profile; needs Redis).

## Known limitations / modernization path

- Spring Boot 1.5.3 / JDK 8 / MySQL connector 5.1.41 are long EOL.
  A modernization pass would move to Spring Boot 3.x + JDK 17,
  `com.mysql:mysql-connector-j`, and spring-kafka 3.x, and replace
  fastjson 1.2.31 (known CVEs) with Jackson.
- HBase via `spring-boot-starter-hbase` 1.0.0 is unmaintained; the
  compose HBase service is best-effort for local demo purposes.
- No auth hardening beyond the passbook `AuthCheckInterceptor`;
  do not expose these ports publicly as-is.

## License

Personal portfolio project.
