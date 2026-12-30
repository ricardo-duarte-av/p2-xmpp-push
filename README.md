# p2 – XEP-0357 Push App Server

An [XEP-0357: Push Notifications](https://xmpp.org/extensions/xep-0357.html) app server. It relays push messages from a user's XMPP server to push services such as Google Firebase Cloud Messaging (FCM) or the Apple Push Notification Service (APNS).

To learn how the protocol works and what data each party sees, read **[How it works](docs/how-it-works.md)**. For a bare-metal install with systemd, read [docs/install.md](docs/install.md).

## Deploying with Docker

A container image is built and published to the GitHub Container Registry on every push:

| Tag | Built from |
|-----|------------|
| `ghcr.io/ricardo-duarte-av/p2-xmpp-push:latest` | the default branch |
| `ghcr.io/ricardo-duarte-av/p2-xmpp-push:<branch>` | each branch |
| `ghcr.io/ricardo-duarte-av/p2-xmpp-push:sha-<commit>` | each commit |
| `ghcr.io/ricardo-duarte-av/p2-xmpp-push:<version>` | each `v*` git tag |

Images are built for `linux/amd64` and `linux/arm64`.

### 1. Prerequisites

- Docker with the Compose plugin.
- An XMPP server that accepts external components ([XEP-0114](https://xmpp.org/extensions/xep-0114.html)). The ejabberd example is below.
- A DNS name for the push component, such as `p2.yourserver.tld`. It must be served by your XMPP server.
- Credentials for at least one push service:
  - **FCM**: a service account JSON file from the [Firebase Console](https://console.firebase.google.com) (Project settings → Service accounts → Generate new private key).
  - **APNS**: a certificate and private key in PEM format, and your app's bundle ID.

### 2. Get the files

```sh
git clone https://github.com/ricardo-duarte-av/p2-xmpp-push.git
cd p2-xmpp-push
```

All you need is `docker-compose.yaml`, so you can also copy that file alone into an empty directory.

### 3. Create the configuration

The compose file mounts `./config` read-only at `/etc/p2` inside the container. p2 reads `/etc/p2/config.json`.

```sh
mkdir config
cp p2.conf.example config/config.json
cp /path/to/service-account.json config/service-account-file.json   # FCM
# cp apns_certificate.pem apns_privatekey.pem config/                # APNS
```

Edit `config/config.json`:

```json
{
    "host": "host.docker.internal",
    "port": 5347,
    "jid": "p2.yourserver.tld",
    "sharedSecret": "verysecure",
    "debug": false,
    "dbUrl": "jdbc:sqlite:/var/lib/p2/p2.db",
    "fcm": {
        "serviceAccountFile": "/etc/p2/service-account-file.json"
    }
}
```

| Key | Meaning |
|-----|---------|
| `host`, `port` | Where p2 connects to your XMPP server's component port. Use `host.docker.internal` if the XMPP server runs on the Docker host. Use the service name if it runs in the same compose project. |
| `jid` | The component's domain. It must match the XMPP server's configuration. |
| `sharedSecret` | The component password set on the XMPP server. |
| `debug` | Logs all XMPP traffic to stdout. |
| `dbUrl` | Optional; defaults to `jdbc:sqlite:/var/lib/p2/p2.db`. The compose file keeps that directory in the `p2-data` volume. See [Database](#database). |
| `fcm.serviceAccountFile` | Path inside the container to the FCM service account JSON. Optional: `fcm.collapse` (default `true`). |
| `apns` | Optional. Takes `certificate`, `privateKey`, `bundleId` and `sandbox`. Remove the block if you don't use APNS. |

The container runs as UID 1000, so it must be able to read the files in `config/`:

```sh
chmod 644 config/*
```

### 4. Configure your XMPP server

p2 connects out to the XMPP server as an external component; it listens on no port of its own. Example for ejabberd:

```yaml
listen:
  -
    port: 5347
    module: ejabberd_service
    access: all
    shaper_rule: fast
    ip: "0.0.0.0"
    hosts:
      "p2.yourserver.tld":
        password: "verysecure"
```

If the XMPP server runs on the Docker host, bind it to an address the container can reach (`0.0.0.0` or the Docker bridge address, usually `172.17.0.1`), not `127.0.0.1`. Then firewall port 5347 from the outside world.

### 5. Start it

```sh
docker compose up -d
docker compose logs -f p2
```

p2 retries the connection every 5 seconds until the XMPP server accepts it. To upgrade:

```sh
docker compose pull && docker compose up -d
```

To apply configuration changes, run `docker compose restart p2`.

### Logs

`docker compose logs -f p2` shows startup, the connection to the XMPP server, and every registration, unregistration and push, with the reason when one is rejected. A healthy start looks like this:

```
[INFO] FileConfiguration - Reading configuration from /etc/p2/config.json
[INFO] P2 - Starting p2 as component p2.yourserver.tld, XMPP server host.docker.internal:5347
[INFO] P2 - Push services enabled: [FCM]
[INFO] TargetStore - Using database jdbc:sqlite:/var/lib/p2/p2.db
[INFO] P2 - Connected to XMPP server host.docker.internal:5347 as component p2.yourserver.tld
```

Common connection errors:

| Message | Cause |
|---------|-------|
| `UnknownHostException` | `host` does not resolve from inside the container. |
| `ConnectException Connection refused` | Nothing listens on `host:port`, or the XMPP server listens only on `127.0.0.1`. |
| `not-authorized`, or `server closed the connection right after the handshake` | `jid` or `sharedSecret` does not match the XMPP server's component configuration. |

Log lines name the sending server's domain and the push node, never user JIDs or push tokens. To get more detail, set `P2_LOG_LEVEL=debug` in the service's `environment:`. `"debug": true` in `config.json` additionally dumps all XMPP traffic, including secrets, so use it only for troubleshooting.

### 6. Point your client at it

Your client app must be built with your own push credentials and with `p2.yourserver.tld` as its app server. For Conversations, see [docs/install.md](docs/install.md#building-conversations).

### Database

p2 stores one row per registered device: the hashed account/device ID, the push token, the node ID and the secret. By default it keeps them in an SQLite file at `/var/lib/p2/p2.db`, which the compose file puts in the `p2-data` volume. The table is created on first start, so there is nothing to set up.

To back it up while p2 is running, use SQLite's online backup:

```sh
docker run --rm -v p2-xmpp-push_p2-data:/data:ro -v "$PWD":/backup alpine \
  sh -c 'apk add -q sqlite && sqlite3 /data/p2.db ".backup /backup/p2-backup.db"'
```

The volume name is prefixed with the compose project name, which is the directory name by default. Run `docker volume ls` to check it.

MariaDB is still supported (version 10.1.4 or later). Set `dbUrl` to, for example, `jdbc:mariadb://db:3306/p2?characterEncoding=utf8`, and add `dbUsername` and `dbPassword`.

### Configuration via environment variables

If no `-c` argument is given, p2 reads its configuration from environment variables instead. To use them, override the entrypoint on the `p2` service, which drops the default `-c` argument, and add an `environment:` section:

```yaml
    entrypoint: ["java", "--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow", "-jar", "/opt/p2/p2.jar"]
```

Required variables:

`P2_JABBER_ID`, `P2_HOSTNAME`, `P2_PORT` and `P2_SHARED_SECRET`. Optional: `P2_DATABASE_URL` (defaults to SQLite as above), `P2_DATABASE_USERNAME` and `P2_DATABASE_PASSWORD` (for MariaDB), and `P2_SERVICE_ACCOUNT_FILE` and `P2_FCM_COLLAPSE` (FCM), or `P2_APNS_CERTIFICATE`, `P2_APNS_PRIVATE_KEY`, `P2_APNS_BUNDLE_ID` and `P2_APNS_SANDBOX` (APNS). If you set any variable of a push service, you must set all of that service's variables.

## Building the image yourself

```sh
docker build -t p2 .
```

Or uncomment `build: .` in `docker-compose.yaml` and run `docker compose up -d --build`.

## License

See [LICENSE](LICENSE). p2 is open source and closed contribution upstream; see [How it works](docs/how-it-works.md) for the original notes.
