# Ember — interactive cache playground

Open [index.html](index.html) in a browser. The server is an educational Python RESP2
subset, not Redis itself or a production replacement.

## Python quick start

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements-dev.txt
.\.venv\Scripts\python.exe -m unittest discover -s tests -v
.\.venv\Scripts\python.exe server.py
```

In another terminal:

```powershell
.\.venv\Scripts\python.exe demo_app.py
```

The server defaults to `127.0.0.1:6379`. Stop with Ctrl+C. Cached data is lost on
restart. Use `--host`, `--port`, `--max-bytes`, `--max-clients`, and `--timeout`
to configure the local server.