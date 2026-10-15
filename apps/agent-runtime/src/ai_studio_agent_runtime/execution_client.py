"""Authenticated, fenced HTTP persistence boundary; never retries model work."""

import httpx

from .contracts import AgentRunStart


class ControlPlaneUnavailable(RuntimeError):
    pass


class RegistrationConflict(ControlPlaneUnavailable):
    pass


class ExecutionClient:
    def __init__(self, base_url: str, request: AgentRunStart, token: str) -> None:
        self.request = request
        self.client = httpx.AsyncClient(
            base_url=base_url.rstrip("/"), timeout=10, follow_redirects=False,
            headers={"Authorization": f"Bearer {token}",
                     "X-Agent-Run-Id": str(request.run_id),
                     "X-Agent-Lease-Epoch": str(request.lease_epoch)},
        )

    async def call(self, action: str, body: dict | None = None) -> dict:
        path = f"/internal/agent-runs/{self.request.run_id}/{action}"
        try:
            response = await self.client.request("GET" if body is None else "POST", path, json=body)
            if action == "register" and response.status_code == 409:
                raise RegistrationConflict("EXECUTION_REGISTRATION_CONFLICT")
            if not response.is_success:
                raise ControlPlaneUnavailable(f"CONTROL_PLANE_HTTP_{response.status_code}")
            return response.json()
        except (httpx.HTTPError, ValueError) as error:
            raise ControlPlaneUnavailable("CONTROL_PLANE_UNAVAILABLE") from error

    async def close(self) -> None:
        await self.client.aclose()
