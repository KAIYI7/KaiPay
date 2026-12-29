# The public demo server

Files to run KaiPay's [public demo mode](../docs/security.md#public-demo-mode) on a small Linux server of its own, or on your own computer in a [separate machine](#on-your-own-computer) inside Docker Desktop. Visitors reach it through a [Cloudflare Tunnel](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/). Everything is simulated, and everything is deleted every night.

These files are for one purpose. Don't use them for an installation with accounts or with data that matters.

## What runs

| Container | Does | Can reach |
| --- | --- | --- |
| `tunnel` | Calls Cloudflare and brings the visitors' requests back | The internet, the server itself and `web` |
| `web` | nginx: the pages, a list of allowed requests, limits for each visitor, the "back in a few minutes" page | `kaipay` |
| `kaipay` | KaiPay in demo mode | `postgres`, `kafka` |
| `postgres`, `kafka` | Data of the day | Each other |

No container publishes a port, and only `tunnel` can open connections to the internet. From outside, the server answers only SSH.

## Set up

You need a server with Ubuntu 24.04, 4 GB of memory and 40 GB of disk, a login with an SSH key, and a tunnel of its own in the Cloudflare dashboard.

Nothing else may run on this server. An update deletes every other Docker image on it, and each reset empties Docker's build cache.

1. Fetch the version you want. Choose a commit on `master` whose checks passed.

   ```sh
   sudo git clone https://github.com/KAIYI7/KaiPay.git /opt/kaipay-demo
   sudo git -C /opt/kaipay-demo checkout --detach <commit>
   ```

2. Install. This sets up Docker, the firewall, security updates and the timers, and builds KaiPay on the server. The demo stays off.

   ```sh
   sudo /opt/kaipay-demo/deploy/demo.sh install demo.example.com
   ```

   If your provider uses another port than 22 for SSH, run `sudo ufw allow <port>/tcp` before this. To change the host name later, run the command again, change the name in step 3 and run `sudo demo on`.

3. In the Cloudflare dashboard, let the tunnel send your host name to `http://web:8080`. The dashboard also shows a command with the tunnel's token. Copy only the long text at its end. Start the command below, paste the token, then press Enter and Ctrl+D.

   ```sh
   sudo tee /var/lib/kaipay-demo/secrets/tunnel-token > /dev/null
   ```

4. Turn off password logins for SSH. Stay connected until a second login with your key has worked.

   ```sh
   echo 'PasswordAuthentication no' | sudo tee /etc/ssh/sshd_config.d/00-keys-only.conf
   sudo systemctl restart ssh
   ```

5. Switch it on.

   ```sh
   sudo demo on
   ```

6. Open your host name in a browser, and `/up` on it. `demo on` tests everything on the server, but not Cloudflare. If the pages don't open, look at the token and the host name in step 3.

## On your own computer

You need Docker Desktop with Docker Engine 28 or later, four processor cores and 4 GB of memory, 25 GB of free disk, and a tunnel of its own in the Cloudflare dashboard. Never use the token of another project's tunnel: Cloudflare would send some of that project's visitors here. The demo gets a Linux machine of its own, which is one container with a separate Docker inside. Your other containers and images stay untouched.

1. Start the machine from the folder of this repository. This takes a few minutes the first time.

   ```sh
   docker compose -f deploy/laptop/compose.yaml up -d --build
   ```

2. Open a command line in it, and follow the steps above from there. Leave out step 4, because the machine has no SSH.

   ```sh
   docker exec -it kaipay-demo bash
   ```

3. In Docker Desktop, turn on "Start Docker Desktop when you sign in".

The commands from "Use" on are for the command line in the machine. What is different from a server:

- **The demo is online only while your computer is on, awake and running Docker Desktop.** Otherwise visitors see an error page from Cloudflare, or [a page of your own](#when-it-is-off), and the uptime service sends an alarm. When Docker Desktop starts again, the demo opens with empty data.
- The machine and its containers can reach the internet, but no private address, so neither your computer nor other devices in your home network. If this block can't be set, Docker in the machine doesn't start. Two things stay possible: the `tunnel` container can look up names through your router, and it can reach your router's public address if the router answers there.
- The demo's disk is a file that can grow to 20 GB. The check for a full disk looks at this one, not at your computer's own disk.
- The machine shares memory with your other containers. It takes at most 2.6 GB and four processor cores. If Docker Desktop runs out of memory, Linux stops programs, and these can be the demo's or your own. So don't run `demo update` and another large build or test at the same time.
- The machine has more rights than an ordinary container, because a Docker runs in it. A visitor would first have to break out of KaiPay's container, which has none of these rights. A rented server separates the demo from your own files better.

These commands are for a command line on your computer, not in the machine. `docker stop kaipay-demo` stops everything until you run `docker start kaipay-demo`. This removes the demo with its data and the tunnel token:

```sh
docker compose -f deploy/laptop/compose.yaml down --volumes --rmi local
```

If a new version changes the files in `deploy/laptop`, remove the machine like this and set it up again.

## Use

| Command | Does |
| --- | --- |
| `sudo demo status` | Open, closed or off, the version, memory and disk |
| `sudo demo off` | Stops everything at once and deletes the data. It stays off after a restart and at night. |
| `sudo demo on` | Starts with empty data |
| `sudo demo reset` | Empties it now |
| `sudo demo update <commit>` | Builds and starts another version. The demo is closed for some minutes. |

If the build of an update fails, the version before starts again. If the test visitor fails, the demo stays closed, and the command shows how to go back. If your connection breaks during an update, run it again.

To use a new tunnel token, put it into its file as in step 3. Then run `sudo demo off` and `sudo demo on`.

If you can't reach the server, block the host name in the Cloudflare dashboard.

## The reset

Every night at 05:00 Malaysian time, and after every start of the server:

1. The site closes and shows "back in a few minutes".
2. KaiPay, PostgreSQL and Kafka are deleted with their data and their logs, and start empty.
3. A test visitor pays, captures, refunds, and checks that closed addresses are refused and that KaiPay tells visitors apart.
4. Only then does the site open. If anything fails, it stays closed. `journalctl -u kaipay-demo-reset` shows why.

Every five minutes, a check closes the site if the disk is more than 80% full. The next reset deletes the data and opens the site again if there is room.

## When it is off

If the server or the tunnel doesn't answer, Cloudflare shows its own error page. That happens while your computer is off, and for a few minutes during an update. [`offline/worker.mjs`](offline/worker.mjs) shows a short page instead, with links to a video and the code. This is optional. It is a small program that runs at Cloudflare, a [Worker](https://developers.cloudflare.com/workers/), and it needs nothing on the server.

- It sees everything except `/v1/`. KaiPay's own requests go past it, so sessions, payments and their limits for each visitor work without it.
- What the demo answers passes through unchanged, also "back in a few minutes" during a reset. The page appears if there is no answer within 10 seconds, or an error of the tunnel or of Cloudflare. Its status is 503, so search engines and monitors don't take it for the demo.
- `/up` keeps its real answer, so the uptime service still sends its alarm.

Set it up in the Cloudflare dashboard, with your host name instead of `demo.example.com`:

1. Under "Workers & Pages", choose "Create application" and "Start with Hello World!". Name it `demo-offline` and deploy it. Then choose "Edit code", replace everything with the content of `offline/worker.mjs`, and deploy again.
2. In the settings of the Worker, disable the `workers.dev` address and the preview addresses, and turn off the logs under "Observability". They are on at first, and they would store visitors' addresses.
3. Open your domain, then "Workers Routes", and add these two routes in this order. Choose "Fail open" for the second, so that the demo stays reachable when the free plan's 100,000 requests a day are used up. All Workers of your account share this number, and one visitor alone can use it up. Another Worker that is set to "Fail closed" would then show an error until midnight UTC.

   | Route | Worker |
   | --- | --- |
   | `demo.example.com/v1/*` | None |
   | `demo.example.com/*` | `demo-offline` |

4. Try the demo. Then see that visitors are still told apart. Run this on your computer until you stop it with Ctrl+C:

   ```sh
   while true; do curl -s -o /dev/null -w '%{http_code} ' https://demo.example.com/up; done
   ```

   While it shows mostly 429, open `/up` on a phone without Wi-Fi and reload it three times. It must answer every time.
5. Run `sudo demo off` and open the host name again: now the page must appear. Then run `sudo demo on`. This deletes the data, and the uptime service may send an alarm.

To switch it off, delete the second route. Everything is then as before.

Test the Worker on your own computer with Node 22. This doesn't need Cloudflare:

```sh
node --test deploy/offline/worker.test.mjs
```

## Noticing a failure

Let an uptime service look for the word `NO-ALARM` at `https://<your host name>/up` every five minutes, with GET. The word is there if KaiPay answers, or during a reset of up to 25 minutes. It says nothing about PostgreSQL and Kafka. If payments hang, run `sudo demo reset`. If the server itself restarts at night for an update, expect one false alarm. An update also causes one.

## What it keeps

- nginx writes no log of requests. KaiPay's and the tunnel's logs are small and hold no addresses.
- nginx and KaiPay keep visitors' addresses in memory only, to count their limits. Cloudflare sees them too.
- The pages tell Cloudflare not to change them (`no-transform`), so it adds no script for its Web Analytics. Only nginx's own short error pages, for example for too many requests, can still get one.
- There is no backup. The passwords in `/var/lib/kaipay-demo/secrets` are made on the server and are used only between the containers. The tunnel token can be replaced in the Cloudflare dashboard.
- If your provider copies the disk, such a copy can hold a day's made-up data for longer.

## Limits

- nginx allows each visitor 10 requests a second, and one a second of those that can start a session. One visitor is one IPv4 address or one IPv6 network of 64 bits, as in KaiPay.
- KaiPay allows 30,000 payments, captures and refunds an hour. Calculated from a test with 3,000 of them, an hour needs up to 0.3 GB of disk, or 0.6 GB with the largest requests.
- Security updates for Ubuntu, Docker included, install themselves. Those for Java, nginx, PostgreSQL, Kafka and the tunnel come with `demo update`, if the version in these files was raised or its image was renewed. For renewed images alone, update to the commit that `demo status` shows.
- Someone with many addresses can fill all places. `demo reset` ends all sandboxes, and `demo off` stops the demo.
