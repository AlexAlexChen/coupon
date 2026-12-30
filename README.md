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
└── .env.example         # copy to .env; never commit real passwords
```

## Running locally

### 1. Start the middleware

```bash
cp .env.example .env        # set MYSQL_ROOT_PASSWORD etc.
docker compose up -d        # MySQL 3306, Redis 6379, Kafka 9092, HBase ZK 2181
```

The compose file publishes exactly the host ports the committed
`application.yml` files expect (`127.0.0.1:3306/6379/9092/2181`), so no
config edits are needed for a default local run — except the two items
in [Configuration notes](#configuration-notes) below.

### 2. Create the database (if not auto-created)

The compose MySQL service creates database `passbook` on first start
(`MYSQL_DATABASE=passbook`). Tables are created by the services /
seeded per the module code; check `merchants` and `passbook` resources
for any SQL scripts before first run.

### 3. Run the services (JDK 8)

```bash
# terminal 1 — merchants
cd merchants && mvn spring-boot:run         # http://localhost:9527
# (./mvnw will not work: .mvn/wrapper/maven-wrapper.jar is not in the repo;
#  use an installed Maven 3.x with JDK 8, or java -jar target/ImoocMerchants.jar
#  after mvn -DskipTests package)

# terminal 2 — passbook
cd passbook && mvn spring-boot:run          # http://localhost:9528
```

Logs: `merchants/imooc-merchants.log`, `passbook/imooc-passbook.log`
(logging level `debug` in the committed config).

## Configuration notes

Both `application.yml` files currently hardcode local values. Before
publishing or deploying anywhere, externalize them (Spring Boot relaxed
binding makes this a no-code change):

| Setting | Current value | Env override |
|---|---|---|
| Datasource URL | `jdbc:mysql://127.0.0.1:3306/passbook?autoReconnect=true` | `SPRING_DATASOURCE_URL` |
| Datasource user | `root` | `SPRING_DATASOURCE_USERNAME` |
| Datasource password | *(empty in main config; a real password is hardcoded in the **test** `application.yml` files — remove it)* | `SPRING_DATASOURCE_PASSWORD` |
| Kafka bootstrap | `127.0.0.1:9092` | `SPRING_KAFKA_BOOTSTRAP_SERVERS` |
| Redis host/port | `127.0.0.1:6379` | `SPRING_REDIS_HOST` / `SPRING_REDIS_PORT` |
| HBase quorum | `127.0.0.1:2181` | `SPRING_DATA_HBASE_QUORUM` |

Two things **must** be fixed before the first run on a new machine:

1. **`spring.data.hbase.rootDir`** defaults to `file:///tmp/hbase/root_dir`
   (override with the `HBASE_ROOT_DIR` environment variable).
2. **MySQL root password**: configs read `SPRING_DATASOURCE_PASSWORD` from the environment (empty by default). If you
   set `MYSQL_ROOT_PASSWORD` in `.env` (recommended), export the same
   value as `SPRING_DATASOURCE_PASSWORD` when starting both services.

See `.env.example` for the full list.

## Demo flow

With middleware and both services up:

1. **Create a merchant** (merchants service). Every merchants request
   needs the header `token: imooc-passbook-merchants`
   (`AuthCheckInterceptor` / `Constants.TOKEN`), otherwise it returns
   HTTP 500 `Header 中缺少 token!`:
   ```bash
   curl -X POST http://localhost:9527/merchants/create \
     -H 'Content-Type: application/json' \
     -H 'token: imooc-passbook-merchants' \
     -d '{"name":"Demo Coffee","logoUrl":"https://example.com/logo.png","businessLicenseUrl":"https://example.com/license.png","phone":"555-0100","address":"Chicago, IL"}'
   # -> {"errorCode":0,"errorMsg":"","data":{"id":1}}
   curl http://localhost:9527/merchants/1 -H 'token: imooc-passbook-merchants'
   ```
   (`POST /merchants/drop` publishes a coupon template to Kafka.)
2. **Create a user** (passbook service):
   `POST http://localhost:9528/passbook/createuser`
3. **Claim a coupon template**:
   `POST http://localhost:9528/passbook/gainpasstemplate`
   — the template event flows merchants → Kafka → passbook; inventory
   is tracked in Redis.
4. **View the user's passes**:
   `GET http://localhost:9528/passbook/userpassinfo`
   and check remaining stock via
   `GET http://localhost:9528/passbook/inventoryinfo`.
5. **Redeem a pass**:
   `POST http://localhost:9528/passbook/userusepass`,
   then confirm with `GET http://localhost:9528/passbook/userusedpassinfo`.
6. **Feedback**: `POST /passbook/createfeedback`,
   `GET /passbook/getfeedback`.
7. **Merchant token upload** (passbook service): `GET /upload` serves
   the upload page, `POST /token` accepts the token file,
   `GET /uploadStatus` reports progress.

Request/response bodies are defined by the VO classes under
`com.imooc.passbook.vo` in each module (e.g. `CreateMerchantsRequest`,
`GainPassTemplateRequest`, `PassTemplate`, `InventoryResponse`).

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
