# MinecraftDB local demo

A read-only browser for your Minecraft books. No external Python dependencies.

## Run

Python 3.10+:

```sh
# Configure privately, do not commit credentials.
export MCDB_URL=http://127.0.0.1:8765/api/v1
export MCDB_API_KEY_FILE=/path/to/private-key-file
python demo/server.py
```

Windows PowerShell:

```powershell
$env:MCDB_URL = 'http://127.0.0.1:8765/api/v1'
$env:MCDB_API_KEY_FILE = "$env:USERPROFILE\.ssh\minecraftdb-api-key.txt"
python demo/server.py
```

Open http://127.0.0.1:8080. Optional `--port 8081`. The key is loaded from `MCDB_API_KEY`, then `MCDB_API_KEY_FILE`, then `~/.ssh/minecraftdb-api-key.txt`. Missing credentials cause startup to fail clearly. Use your own HTTPS API URL if Minecraft runs elsewhere.

## Features

- Tables and capacity, global statistics, health indication.
- Text/prefix/JSON-field search with cursor-based load-more.
- Read-only book view with pages, optional pretty JSON and copy.
- Export a table to JSON, inspect integrity reports.

## Security

The API key is added only by the local Python proxy. It is not embedded in HTML, browser JavaScript or localStorage. Only explicitly allowlisted GET routes are forwarded. Writes are rejected. Redirects are not followed with your token. Host checks protect the loopback service against DNS rebinding.

Bind only to `127.0.0.1`. Changing `--host` can expose the table contents without user authentication, even though the upstream token stays server-side. This is a local demonstration tool, not a public multi-user admin panel. Do not expose it through a public tunnel.

## Tests

```sh
python -m unittest discover -s demo -p 'test_*.py'
```

## Hosting behind a reverse proxy

The page uses relative API paths, so it can live under a sub-path. Run it on 127.0.0.1 and pass the public hostname, for example `python demo/server.py --port 8766 --allow-host example.org`, then proxy a path such as `/minecraftdb/web/*` to it with the prefix stripped. Restrict access with an IP allowlist, because the page shows your data.
