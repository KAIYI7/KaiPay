# Run KaiPay on your computer

Four steps: start PostgreSQL and Kafka, start the backend, create an account, start the pages. All payments are simulated. For a first look without any setup, use the [public demo](https://kaipay.kybuilds.com).

## What you need

- **JDK 25.** If another JDK is selected, set `JAVA_HOME`. The Maven wrapper in `backend/` brings its own Maven 3.9.16; check with `sh ./mvnw -version` that it uses JDK 25.
- **Node.js 22 or newer** with npm.
- **Docker** with Docker Compose.
- Git, and internet access for the first download of packages and images.

## Before you start

The Compose file uses fixed container names (`kaipay-*`), fixed ports and a PostgreSQL volume that stays. So a new clone does not mean a new database. Look first with `docker compose ps -a` and `docker volume ls`. Never point KaiPay at a database that you want to keep as it is: the backend changes its schema at the start.

For a second copy beside the first, choose other container names, ports and another volume. Compose's `-p` alone does not change fixed names or ports. Then change the backend's connection variables and the frontend's proxy too.

| Service | Port on your computer |
| --- | --- |
| Pages (Vite) | 28081 |
| Backend | 28080 |
| PostgreSQL 16 | 25432 |
| Kafka | 29092 (between containers: `kafka:9092`) |
| Kafka UI | 28048 |

All of them listen on this computer only. Kafka and Kafka UI have no password, so keep it that way.

## 1. Start PostgreSQL and Kafka

```sh
git clone https://github.com/KAIYI7/KaiPay.git
cd KaiPay
docker compose up -d
docker compose ps
```

## 2. Start the backend

In a new terminal, from the root of the repository:

```sh
cd backend
sh ./mvnw clean package -DskipTests
java -jar target/KaiPay-0.0.1-SNAPSHOT.jar --spring.profiles.active=local
```

On Windows, use `.\mvnw.cmd` instead of `sh ./mvnw`. Wait for the line `Started KaiPayApplication`.

- This builds without running the tests. [Testing](testing.md) says how to run them.
- `spring-boot:run` alone does not create the JAR, and the account command in the next step needs it.
- The `local` profile knows the connection of the Compose file and listens on this computer only. Sign-in and CSRF protection stay on. Every other installation must set its database and Kafka itself.
- Copying `.env.example` to `.env` changes nothing for Java or Maven. Set variables in the terminal that starts the process; see [backend configuration](../backend/README.md#configuration).
- Flyway creates the tables and two sample merchants, but no account.

## 3. Create an account

There is no default login. In another terminal, follow [operator provisioning](../backend/README.md#operator-provisioning). Create a merchant user, and an administrator if you want to see the diagnostics. They must be two accounts.

## 4. Start the pages

In another terminal, from the root of the repository:

```sh
cd frontend
npm ci
npm run dev
```

Open `http://localhost:28081` and sign in. The [walkthrough](local-demo.md#merchant-walkthrough) leads through a payment, a capture, refunds and the ledger.

An administrator sees the outbox, dead letters and unfinished payments in the menu. Kafka UI at `http://localhost:28048` shows the topics.

## Stop

Sign out, and stop the pages and the backend with Ctrl+C. Then `docker compose down` in the root of the repository stops PostgreSQL and Kafka and keeps the data. Delete a volume only if you are sure that it is yours and that nobody needs it, and don't use Docker's prune commands for this.

## Versions

| Part | Version | Where it is set |
| --- | --- | --- |
| Java, Spring Boot | 25, 4.1.4 | [backend/pom.xml](../backend/pom.xml) |
| Kafka client | 4.2.2 | Spring Boot |
| Kafka broker | 4.2.2 in the tests and the public demo, 3.8.0 in local development and the load test | [Compose file](../docker-compose.yml), [demo](../deploy/compose.yaml), [load test](../load-test/compose.yaml) |
| PostgreSQL | 16 | The same files |
| Redis, optional | 8.12 in the load test | [Several instances](security.md#several-instances) |
| React, TypeScript, Vite, Tailwind CSS | 18, 5, 6, 3 | [package-lock.json](../frontend/package-lock.json) |

The database schema is at V20, one numbered file for each change, in [`db/migration`](../backend/src/main/resources/db/migration). KaiPay still uses Jackson 2 through Spring Boot's compatibility module, so its JSON stays as it was. That will need a migration one day.
