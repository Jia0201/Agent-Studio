"""观察框架真实压缩，不在平台实现第二套上下文裁剪逻辑。"""

import hashlib
import json
from contextvars import ContextVar

from agentscope.middleware import MiddlewareBase

model_call_purpose: ContextVar[str] = ContextVar("agent_model_call_purpose", default="reply")


class ContextObservationMiddleware(MiddlewareBase):
    def __init__(self, member_key, emit, redact=lambda value: value):
        self.member_key, self.emit, self.redact = member_key, emit, redact

    def snapshot(self, agent):
        value = self.redact({"messages": [m.model_dump(mode="json") for m in agent.state.context],
                             "summary": agent.state.summary})
        encoded = json.dumps(value, ensure_ascii=False, sort_keys=True).encode()
        return {"contextHash": hashlib.sha256(encoded).hexdigest(),
                "messageCount": len(agent.state.context), "byteCount": len(encoded)}

    async def on_compress_context(self, agent, input_kwargs, next_handler):
        before = self.snapshot(agent)
        token = model_call_purpose.set("context_compression")
        try:
            await next_handler()
        except BaseException:
            await self.emit("context.compression.failed", {"before": before}, self.member_key)
            raise
        finally:
            model_call_purpose.reset(token)
        after = self.snapshot(agent)
        # 框架每轮都可能检查阈值；未改变内容时不伪造“已压缩”事件。
        if before["contextHash"] != after["contextHash"]:
            await self.emit("context.compression.completed", {"before": before, "after": after}, self.member_key)
