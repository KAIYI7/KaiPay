# The public demo server

Files to run KaiPay's [public demo mode](../docs/security.md#public-demo-mode) on a small Linux server of its own. Visitors reach it through a [Cloudflare Tunnel](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/). Everything is simulated, and everything is deleted every night.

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

## Noticing a failure

Let an uptime service look for the word `NO-ALARM` at `https://<your host name>/up` every five minutes, with GET. The word is there if KaiPay answers, or during a reset of up to 25 minutes. It says nothing about PostgreSQL and Kafka. If payments hang, run `sudo demo reset`. If the server itself restarts at night for an update, expect one false alarm. An update also causes one.

## What it keeps

- nginx writes no log of requests. KaiPay's and the tunnel's logs are small and hold no addresses.
- nginx and KaiPay keep visitors' addresses in memory only, to count their limits. Cloudflare sees them too.
- There is no backup. The passwords in `/var/lib/kaipay-demo/secrets` are made on the server and are used only between the containers. The tunnel token can be replaced in the Cloudflare dashboard.
- If your provider copies the disk, such a copy can hold a day's made-up data for longer.

## Limits

- nginx allows each visitor 10 requests a second, and one a second of those that can start a session. One visitor is one IPv4 address or one IPv6 network of 64 bits, as in KaiPay.
- KaiPay allows 30,000 payments, captures and refunds an hour. Calculated from a test with 3,000 of them, an hour needs up to 0.3 GB of disk, or 0.6 GB with the largest requests.
- Security updates for Ubuntu, Docker included, install themselves. Those for Java, nginx, PostgreSQL, Kafka and the tunnel come with `demo update`, if the version in these files was raised or its image was renewed. For renewed images alone, update to the commit that `demo status` shows.
- Someone with many addresses can fill all places. `demo reset` ends all sandboxes, and `demo off` stops the demo.
