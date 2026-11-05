"""Validate frozen adapter parameters without importing or constructing an SDK client."""
from .model_parameter_keys import PARAMETERS, REASONING_EFFORTS


def validate_model_parameters(adapter, parameters):
    if not isinstance(parameters, dict):
        raise ValueError("MODEL_PARAMETER_INVALID")
    if set(parameters) - PARAMETERS[adapter]:
        error = {"anthropic": "ANTHROPIC_PARAMETER_NOT_SUPPORTED",
                 "openai-responses": "RESPONSES_PARAMETER_NOT_SUPPORTED"}
        raise ValueError(error.get(adapter, "MODEL_PARAMETER_NOT_SUPPORTED"))
    if "reasoning_effort" in parameters:
        effort = parameters["reasoning_effort"]
        if not isinstance(effort, str) or effort not in REASONING_EFFORTS[adapter]:
            raise ValueError("AGENT_REASONING_EFFORT_UNSUPPORTED")
    if adapter != "anthropic":
        return
    maximum = parameters.get("max_tokens")
    if type(maximum) is not int or maximum <= 0:
        raise ValueError("ANTHROPIC_MAX_TOKENS_REQUIRED")
    if "thinking" not in parameters:
        return
    thinking = parameters["thinking"]
    if (not isinstance(thinking, dict) or thinking.get("type") not in ("enabled", "disabled")
            or set(thinking) - {"type", "budget_tokens"}):
        raise ValueError("MODEL_PARAMETER_INVALID")
    if thinking["type"] != "enabled":
        return
    budget = thinking.get("budget_tokens")
    if type(budget) is not int or budget <= 0:
        raise ValueError("ANTHROPIC_THINKING_BUDGET_REQUIRED")
    if budget >= maximum:
        raise ValueError("ANTHROPIC_THINKING_BUDGET_EXCEEDS_MAX_TOKENS")
    if "temperature" in parameters or "top_p" in parameters:
        raise ValueError("ANTHROPIC_THINKING_SAMPLING_CONFLICT")
