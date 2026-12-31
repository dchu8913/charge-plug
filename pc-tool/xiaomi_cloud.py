"""Small, in-memory Xiaomi QR login client for acquiring LAN device tokens.

QR authentication and RC4 request signing are adapted from Piotr Machowski's
MIT-licensed Xiaomi-cloud-tokens-extractor (copyright 2020 Piotr Machowski):
https://github.com/PiotrMachowski/Xiaomi-cloud-tokens-extractor
See THIRD_PARTY_NOTICES.txt for the license. This module performs no device
control, opens no browser/server, writes no credentials, and emits no logs.

The caller displays begin()'s image bytes and runs wait() on a worker thread.
Keep returned device dictionaries private: their ``token`` values are secrets.
Dependencies: requests and pycryptodome.
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import secrets
import string
import threading
import time
from typing import Any
from urllib.parse import urljoin, urlparse

import requests
from Crypto.Cipher import ARC4


class XiaomiCloudError(RuntimeError):
    """A user-facing error containing no response body, URL, or credentials."""


class XiaomiLoginCancelled(XiaomiCloudError):
    """The caller cancelled login or closed the client."""


class _RequestTimeout(XiaomiCloudError):
    pass


class XiaomiQRLogin:
    """One QR login session; use sequentially from one worker thread.

    begin() returns PNG/JPEG bytes. wait(cancel_event) finishes authentication
    within approximately two minutes. devices() returns only the five requested
    fields, including LAN tokens. close() clears in-memory authentication state.
    A new instance is recommended when generating a replacement QR code.
    """

    _ACCOUNT = "https://account.xiaomi.com"
    _REGIONS = {"cn", "de", "us", "ru", "tw", "sg", "in", "i2"}
    _TIMEOUT = (5, 10)

    def __init__(self) -> None:
        self._session = requests.Session()
        prefix = "".join(secrets.choice(string.ascii_lowercase) for _ in range(18))
        suffix = "".join(secrets.choice("ABCDE") for _ in range(13))
        self._agent = f"{prefix}-{suffix} APP/com.xiaomi.mihome APPV/10.5.201"
        self._session.headers.update({"User-Agent": self._agent})
        device_id = "".join(secrets.choice(string.ascii_lowercase) for _ in range(6))
        for domain in (".mi.com", ".xiaomi.com"):
            self._session.cookies.set("deviceId", device_id, domain=domain)
            self._session.cookies.set("sdkVersion", "accountsdk-18.8.15", domain=domain)
        self._closed = threading.Event()
        self._poll_url: str | None = None
        self._deadline = 0.0
        self._security: str | None = None
        self._service_token: str | None = None
        self._user_id: str | None = None

    @staticmethod
    def _trusted_url(url: str) -> bool:
        try:
            parsed = urlparse(url)
            host = (parsed.hostname or "").lower()
            return (
                parsed.scheme == "https"
                and parsed.port in (None, 443)
                and parsed.username is None
                and parsed.password is None
                and any(host == base or host.endswith("." + base)
                        for base in ("xiaomi.com", "mi.com", "mi-img.com"))
            )
        except (TypeError, ValueError):
            return False

    def _check(self, cancel_event: threading.Event | None = None) -> None:
        if self._closed.is_set() or (cancel_event is not None and cancel_event.is_set()):
            raise XiaomiLoginCancelled("已取消米家登录。")

    def _request(
        self,
        method: str,
        url: str,
        *,
        cancel_event: threading.Event | None = None,
        timeout: tuple[float, float] | None = None,
        **kwargs: Any,
    ) -> requests.Response:
        self._check(cancel_event)
        request_method = method
        request_kwargs = dict(kwargs)
        for _ in range(6):
            if not self._trusted_url(url):
                raise XiaomiCloudError("小米登录返回了无法识别的服务地址，请更新工具后重试。")
            self._check(cancel_event)
            try:
                response = self._session.request(
                    request_method, url, timeout=timeout or self._TIMEOUT,
                    allow_redirects=False, **request_kwargs,
                )
            except requests.Timeout:
                raise _RequestTimeout("连接小米服务超时，请检查网络后重试。") from None
            except requests.RequestException:
                raise XiaomiCloudError("无法连接小米服务，请检查网络后重试。") from None
            self._check(cancel_event)
            if response.status_code in (301, 302, 303, 307, 308):
                location = response.headers.get("Location")
                response.close()
                if not location:
                    raise XiaomiCloudError("小米登录跳转失败，请重新扫码。")
                url = urljoin(url, location)
                request_kwargs.pop("params", None)
                if response.status_code == 303 or (
                    response.status_code in (301, 302) and request_method.upper() == "POST"
                ):
                    request_method = "GET"
                    request_kwargs.pop("data", None)
                    request_kwargs.pop("json", None)
                continue
            if response.status_code != 200:
                response.close()
                raise XiaomiCloudError("小米服务暂时不可用，请稍后重新扫码。")
            return response
        raise XiaomiCloudError("小米登录跳转次数过多，请重新扫码。")

    @staticmethod
    def _json(response: requests.Response) -> dict[str, Any]:
        try:
            payload = json.loads(response.text.removeprefix("&&&START&&&"))
        except (ValueError, UnicodeError):
            raise XiaomiCloudError("小米服务返回了无法识别的数据，请重新扫码。") from None
        if not isinstance(payload, dict):
            raise XiaomiCloudError("小米服务返回了无法识别的数据，请重新扫码。")
        return payload

    def begin(self) -> bytes:
        """Create a pending login and return its QR image without opening UI."""
        self._check()
        self._poll_url = None
        self._security = self._service_token = self._user_id = None
        params: dict[str, str] = {
            "_qrsize": "480",
            "qs": "%3Fsid%3Dxiaomiio%26_json%3Dtrue",
            "callback": "https://sts.api.io.mi.com/sts",
            "_hasLogo": "false",
            "sid": "xiaomiio",
            "serviceParam": "",
            "_locale": "zh_CN",
            "_dc": str(int(time.time() * 1000)),
        }
        # Discover current service parameters first; Xiaomi can change callback
        # values independently of the QR endpoint. The known QR defaults remain
        # usable when the service page offers no such fields.
        seed_response = self._request(
            "GET", self._ACCOUNT + "/pass/serviceLogin",
            params={"sid": "xiaomiio", "_json": "true", "_locale": "zh_CN"},
        )
        try:
            seed = self._json(seed_response)
            for key in ("callback", "qs", "serviceParam"):
                if isinstance(seed.get(key), str) and seed[key]:
                    params[key] = seed[key]
        except XiaomiCloudError:
            pass
        finally:
            seed_response.close()
        response = self._request("GET", self._ACCOUNT + "/longPolling/loginUrl", params=params)
        try:
            payload = self._json(response)
        finally:
            response.close()
        qr_url = payload.get("qr")
        poll_url = payload.get("lp")
        if not isinstance(qr_url, str) or not isinstance(poll_url, str):
            raise XiaomiCloudError("无法生成小米登录二维码，请稍后重试。")
        if not self._trusted_url(poll_url):
            raise XiaomiCloudError("无法生成小米登录二维码，请更新工具后重试。")
        image_response = self._request("GET", qr_url)
        try:
            image = image_response.content
        finally:
            image_response.close()
        if len(image) > 2 * 1024 * 1024 or not (
            image.startswith(b"\x89PNG\r\n\x1a\n") or image.startswith(b"\xff\xd8\xff")
        ):
            raise XiaomiCloudError("小米登录二维码图片无效，请重新生成。")
        try:
            lifetime = min(120.0, max(1.0, float(payload.get("timeout", 120))))
        except (TypeError, ValueError, OverflowError):
            lifetime = 120.0
        self._poll_url = poll_url
        self._deadline = time.monotonic() + lifetime
        return image

    def wait(self, cancel_event: threading.Event) -> None:
        """Poll for QR confirmation. No GUI calls or credential output occur."""
        self._check(cancel_event)
        if not self._poll_url:
            raise XiaomiCloudError("请先生成米家登录二维码。")
        payload: dict[str, Any] | None = None
        while time.monotonic() < self._deadline:
            self._check(cancel_event)
            try:
                response = self._request(
                    "GET", self._poll_url, timeout=(5, 5), cancel_event=cancel_event,
                )
            except _RequestTimeout:
                continue
            try:
                candidate = self._json(response)
            finally:
                response.close()
            if all(candidate.get(key) for key in ("userId", "ssecurity", "location")):
                payload = candidate
                break
            # A pending acknowledgement is harmless; unexpected server errors
            # are reported without including their body or authentication URL.
            if candidate.get("code") not in (None, 0, "0", 70016, "70016"):
                raise XiaomiCloudError("小米登录未完成，请重新扫码并在手机上确认。")
            if cancel_event.wait(0.5):
                self._check(cancel_event)
        self._check(cancel_event)
        if payload is None:
            self._poll_url = None
            raise XiaomiCloudError("二维码已过期，请重新生成并扫码。")
        location = payload.get("location")
        security = payload.get("ssecurity")
        if not isinstance(location, str) or not isinstance(security, str):
            raise XiaomiCloudError("小米登录验证失败，请重新扫码。")
        try:
            if len(base64.b64decode(security, validate=True)) < 8:
                raise ValueError
        except (ValueError, TypeError):
            raise XiaomiCloudError("小米登录验证失败，请重新扫码。") from None
        response = self._request("GET", location, cancel_event=cancel_event)
        try:
            # Redirect chains may set this cookie before their final response.
            tokens = [cookie.value for cookie in self._session.cookies
                      if cookie.name == "serviceToken" and cookie.value
                      and (cookie.domain.lstrip(".") == "api.io.mi.com"
                           or cookie.domain.lstrip(".").endswith(".api.io.mi.com"))]
            if not tokens:
                tokens = [cookie.value for cookie in response.cookies
                          if cookie.name == "serviceToken" and cookie.value]
            if not tokens:
                raise XiaomiCloudError("未能取得米家登录凭据，请重新扫码。")
            self._check(cancel_event)
            self._security = security
            self._service_token = tokens[-1]
            self._user_id = str(payload["userId"])
            self._poll_url = None
        finally:
            response.close()

    @staticmethod
    def _signature(path: str, signed_nonce: str, fields: dict[str, str]) -> str:
        items = ["POST", path.removeprefix("/app"), *(f"{key}={value}" for key, value in fields.items()), signed_nonce]
        return base64.b64encode(hashlib.sha1("&".join(items).encode()).digest()).decode()

    @staticmethod
    def _rc4(key: str, data: bytes) -> bytes:
        cipher = ARC4.new(base64.b64decode(key))
        cipher.encrypt(bytes(1024))
        return cipher.encrypt(data)

    def _api(self, region: str, path: str, data: dict[str, Any]) -> dict[str, Any]:
        self._check()
        if not all((self._security, self._service_token, self._user_id)):
            raise XiaomiCloudError("请先扫码登录米家。")
        nonce = base64.b64encode(os.urandom(8) + (int(time.time() / 60)).to_bytes(4, "big")).decode()
        try:
            signed_nonce = base64.b64encode(hashlib.sha256(
                base64.b64decode(self._security or "", validate=True) + base64.b64decode(nonce)
            ).digest()).decode()
            fields = {"data": json.dumps(data, separators=(",", ":"), ensure_ascii=False)}
            fields["rc4_hash__"] = self._signature(path, signed_nonce, fields)
            encrypted = {key: base64.b64encode(self._rc4(signed_nonce, value.encode())).decode()
                         for key, value in fields.items()}
            encrypted["signature"] = self._signature(path, signed_nonce, encrypted)
            encrypted["ssecurity"] = self._security or ""
            encrypted["_nonce"] = nonce
        except (ValueError, TypeError):
            raise XiaomiCloudError("米家登录凭据无效，请重新扫码。") from None
        host = "api.io.mi.com" if region == "cn" else f"{region}.api.io.mi.com"
        response = self._request(
            "POST", f"https://{host}/app{path}", params=encrypted,
            headers={
                "Accept-Encoding": "identity",
                "Content-Type": "application/x-www-form-urlencoded",
                "x-xiaomi-protocal-flag-cli": "PROTOCAL-HTTP2",
                "MIOT-ENCRYPT-ALGORITHM": "ENCRYPT-RC4",
            },
            cookies={
                "userId": self._user_id or "",
                "yetAnotherServiceToken": self._service_token or "",
                "serviceToken": self._service_token or "",
                "locale": "zh_CN", "timezone": "GMT+08:00", "is_daylight": "0",
                "dst_offset": "0", "channel": "MI_APP_STORE",
            },
        )
        try:
            try:
                raw = self._rc4(signed_nonce, base64.b64decode(response.text, validate=True))
                payload = json.loads(raw)
            except (ValueError, TypeError, UnicodeError):
                raise XiaomiCloudError("米家设备列表读取失败，登录可能已失效，请重新扫码。") from None
        finally:
            response.close()
        if not isinstance(payload, dict) or payload.get("code", 0) not in (0, "0"):
            raise XiaomiCloudError("米家设备列表读取失败，请确认米家地区后重新扫码。")
        result = payload.get("result")
        if not isinstance(result, dict):
            raise XiaomiCloudError("米家设备列表格式已变化，请更新工具。")
        return result

    @staticmethod
    def _numeric_id(value: Any) -> int | None:
        try:
            return int(str(value))
        except (ValueError, TypeError):
            return None

    def devices(self, region: str = "cn") -> list[dict[str, str]]:
        """Read owned/shared homes and their devices, returning private tokens.

        The API's ``max_id`` cursor is followed when advertised; repeated cursors
        are rejected. This method intentionally does not filter by device model.
        """
        if region not in self._REGIONS:
            raise XiaomiCloudError("不支持所选米家地区。")
        homes: dict[tuple[int, int], None] = {}
        cursor: Any = None
        seen_cursors: set[str] = set()
        for _ in range(100):
            query: dict[str, Any] = {
                "fg": True, "fetch_share": True, "fetch_share_dev": True,
                "limit": 300, "app_ver": 7,
            }
            if cursor is not None:
                query["max_id"] = cursor
            result = self._api(region, "/v2/homeroom/gethome", query)
            entries = result.get("homelist") or []
            if not isinstance(entries, list):
                raise XiaomiCloudError("米家家庭列表格式已变化，请更新工具。")
            for home in entries:
                if not isinstance(home, dict):
                    continue
                home_id = self._numeric_id(home.get("id", home.get("home_id")))
                owner = self._numeric_id(home.get("uid", home.get("home_owner", self._user_id)))
                if home_id is not None and owner is not None:
                    homes[(home_id, owner)] = None
            if not result.get("has_more"):
                break
            cursor = result.get("max_id")
            marker = str(cursor)
            if cursor is None or marker in seen_cursors:
                raise XiaomiCloudError("米家家庭列表分页失败，请稍后重试。")
            seen_cursors.add(marker)
        else:
            raise XiaomiCloudError("米家家庭列表过长，读取未完成。")

        # The separate device-count endpoint includes shared families that some
        # accounts do not include in gethome's homelist.
        shared = self._api(region, "/v2/user/get_device_cnt", {"fetch_own": True, "fetch_share": True})
        share = shared.get("share")
        if isinstance(share, dict):
            families = share.get("share_family") or []
            for home in families if isinstance(families, list) else []:
                if not isinstance(home, dict):
                    continue
                home_id = self._numeric_id(home.get("home_id"))
                owner = self._numeric_id(home.get("home_owner"))
                if home_id is not None and owner is not None:
                    homes[(home_id, owner)] = None

        found: dict[str, dict[str, str]] = {}
        for home_id, owner in homes:
            cursor = None
            seen_cursors.clear()
            for _ in range(100):
                query = {"home_owner": owner, "home_id": home_id, "limit": 200,
                         "get_split_device": True, "support_smart_home": True}
                if cursor is not None:
                    query["start_did"] = cursor
                result = self._api(region, "/v2/home/home_device_list", query)
                entries = result.get("device_info") or []
                if not isinstance(entries, list):
                    raise XiaomiCloudError("米家设备列表格式已变化，请更新工具。")
                for device in entries:
                    if not isinstance(device, dict) or not device.get("did"):
                        continue
                    record = {key: str(device.get(key) or "")
                              for key in ("did", "name", "model", "localip", "token")}
                    # Prefer a record containing the owner's LAN token when the
                    # same device also occurs in a limited shared-device list.
                    if record["did"] not in found or record["token"]:
                        found[record["did"]] = record
                if not result.get("has_more"):
                    break
                cursor = result.get("max_did") or result.get("next_start_did")
                if cursor is None and entries:
                    cursor = entries[-1].get("did") if isinstance(entries[-1], dict) else None
                marker = str(cursor)
                if cursor is None or marker in seen_cursors:
                    raise XiaomiCloudError("米家设备列表分页失败，请稍后重试。")
                seen_cursors.add(marker)
            else:
                raise XiaomiCloudError("米家设备列表过长，读取未完成。")
        return list(found.values())


    def credentials(self) -> dict[str, str]:
        """Return cloud session credentials for local config export.

        Added in the phone-charge-plug copy; treat values as secrets.
        """
        if not all((self._security, self._service_token, self._user_id)):
            raise XiaomiCloudError('login required')
        return {'userId': self._user_id, 'ssecurity': self._security,
                'serviceToken': self._service_token}

    def close(self) -> None:
        """Stop future work and discard this client's authentication state."""
        self._closed.set()
        self._poll_url = None
        self._security = self._service_token = self._user_id = None
        self._session.cookies.clear()
        self._session.close()
