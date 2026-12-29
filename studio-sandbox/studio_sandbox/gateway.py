"""沙箱无网卡；受控 HTTPS 通过标准 IO 请求此网关，不支持透明 TCP 代理。"""

import asyncio
import base64
import ipaddress
import socket

import httpx

from .contracts import NetworkPolicy


class SandboxRejected(RuntimeError):
    pass


_NAT64_WELL_KNOWN = ipaddress.ip_network("64:ff9b::/96")
_NAT64_LOCAL = ipaddress.ip_network("64:ff9b:1::/48")


def _is_public_ip(address: str) -> bool:
    ip = ipaddress.ip_address(address)
    if (not ip.is_global or ip.is_multicast or ip.is_private or ip.is_loopback
            or ip.is_link_local or ip.is_reserved or ip.is_unspecified):
        return False
    if isinstance(ip, ipaddress.IPv6Address) and (ip in _NAT64_WELL_KNOWN or ip in _NAT64_LOCAL):
        return False
    return True


async def public_address(host):
    resolved = await asyncio.get_running_loop().getaddrinfo(host, 443, type=socket.SOCK_STREAM)
    addresses = [item[4][0] for item in resolved]
    if not addresses or any(not _is_public_ip(address) for address in addresses):
        raise SandboxRejected("EGRESS_DESTINATION_NOT_PUBLIC")
    return addresses[0]


class ApprovedGateway:
    def __init__(self, policy: NetworkPolicy, report):
        self.policy, self.report, self.count = policy, report, 0

    async def request(self, value):
        if (not isinstance(value, dict) or set(value) != {"url", "method"}
                or value["method"] not in {"GET", "HEAD"}):
            raise SandboxRejected("EGRESS_REQUEST_NOT_ALLOWED")
        self.count += 1
        if self.policy.mode != "approved_https" or self.count > self.policy.max_requests:
            raise SandboxRejected("EGRESS_DISABLED_OR_QUOTA_EXCEEDED")
        url = httpx.URL(value["url"])
        if (url.scheme != "https" or url.port not in {None, 443} or url.username or url.password
                or url.fragment or url.host not in self.policy.allowed_hosts):
            raise SandboxRejected("EGRESS_URL_NOT_ALLOWED")
        address = await public_address(url.host)
        # 只记公共目标，不把查询中的用户数据放到运行事件。
        await self.report({"type": "egress.started", "ordinal": self.count,
            "policyVersionId": str(self.policy.version_id), "host": url.host, "method": value["method"]})
        async with httpx.AsyncClient(timeout=8, follow_redirects=False, trust_env=False) as client:
            # 不对不可信响应自动解压，避免压缩炸弹先于解码后的大小检查耗尽 broker 内存。
            request = client.build_request(value["method"], url, headers={"Accept": "*/*", "Accept-Encoding": "identity"})
            request.headers["host"] = url.host
            request.extensions["sni_hostname"] = url.host
            request.url = url.copy_with(host=address)
            response = await client.send(request, stream=True)
            data = bytearray()
            try:
                if response.is_redirect:
                    raise SandboxRejected("EGRESS_REDIRECT_NOT_ALLOWED")
                if response.headers.get("content-encoding", "identity").lower() != "identity":
                    raise SandboxRejected("EGRESS_COMPRESSED_RESPONSE_NOT_ALLOWED")
                async for chunk in response.aiter_raw():
                    data.extend(chunk)
                    if len(data) > self.policy.max_response_bytes:
                        raise SandboxRejected("EGRESS_RESPONSE_TOO_LARGE")
            finally:
                await response.aclose()
        await self.report({"type": "egress.completed", "ordinal": self.count,
            "status": response.status_code, "bytes": len(data)})
        # 不透传 Set-Cookie、认证头或响应中的可执行字段。
        return {"status": response.status_code,
                "contentType": response.headers.get("content-type", "application/octet-stream"),
                "bodyBase64": base64.b64encode(data).decode()}
