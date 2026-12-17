"""Signs in to the application for the command-line scripts, and keeps the session and CSRF token.

The user name and password come from NAVNOTAM_USER and NAVNOTAM_PASSWORD, or are asked for. Storing
warnings needs an administrator account. The password is never printed or written anywhere.
"""
import getpass
import http.cookiejar
import json
import os
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path


def default_base():
    """The application on this computer, at APP_PORT from services.ini in the project folder."""
    port = 8095
    ini = Path(__file__).resolve().parent.parent / "services.ini"
    try:
        for line in ini.read_text(encoding="utf-8").splitlines():
            key, _, value = line.partition("=")
            if key.strip() == "APP_PORT" and value.strip().isdigit():
                port = int(value.strip())
    except OSError:
        pass
    return "http://localhost:%d/navnotam" % port


class Client:
    def __init__(self, base, username=None, password=None):
        self.base = base.rstrip("/") + "/"
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))
        username = username or os.environ.get("NAVNOTAM_USER") or input("User name: ")
        password = password or os.environ.get("NAVNOTAM_PASSWORD") or getpass.getpass("Password: ")
        self.user = self.login(username, password)

    def _token(self):
        for cookie in self.jar:
            if cookie.name == "XSRF-TOKEN":
                return cookie.value
        return None

    def request(self, path, data=None, content_type=None, method=None, timeout=120):
        """Opens a path below the application. Changes carry the CSRF token, as the page's do."""
        headers = {"Accept": "application/json"}
        if content_type:
            headers["Content-Type"] = content_type
        if data is not None or (method and method != "GET"):
            # The token cookie is set on any response, so fetch one first if there is none yet.
            if self._token() is None:
                self.opener.open(self.base + "login.html", timeout=30).read()
            headers["X-XSRF-TOKEN"] = self._token() or ""
        request = urllib.request.Request(self.base + path, data=data, headers=headers, method=method)
        return self.opener.open(request, timeout=timeout)

    def login(self, username, password):
        body = urllib.parse.urlencode({"username": username, "password": password}).encode()
        try:
            with self.request("api/auth/login", body, "application/x-www-form-urlencoded") as response:
                user = json.load(response)
        except urllib.error.HTTPError as e:
            message = json.loads(e.read() or b"{}").get("error", e.reason)
            raise SystemExit(f"Could not sign in: {message}")
        if user.get("mustChangePassword"):
            raise SystemExit("This account must choose a new password first. Sign in once in the browser.")
        return user

    def get_json(self, path, **params):
        query = ("?" + urllib.parse.urlencode(params)) if params else ""
        with self.request(path + query, timeout=60) as response:
            return json.load(response)

    def status_of(self, path):
        try:
            with self.request(path, timeout=60) as response:
                return response.status
        except urllib.error.HTTPError as e:
            return e.code

    def upload(self, path, filename, data, timeout=120):
        """Sends one file as multipart form data, the way the page does."""
        import uuid
        boundary = uuid.uuid4().hex
        safe_name = filename.replace('"', "_").replace("\r", "_").replace("\n", "_")
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="files"; filename="{safe_name}"\r\n'
                f"Content-Type: application/octet-stream\r\n\r\n").encode() + data + f"\r\n--{boundary}--\r\n".encode()
        with self.request(path, body, f"multipart/form-data; boundary={boundary}", timeout=timeout) as response:
            return json.load(response)

    def logout(self):
        try:
            self.request("api/auth/logout", b"", "application/x-www-form-urlencoded", method="POST").read()
        except urllib.error.HTTPError:
            pass
