"""LLM factory and retry policy: retry only 429/503, bounded, never retry client errors."""

import pytest
from langchain_google_genai import ChatGoogleGenerativeAI

from agent_service.agent.llm import (
    LlmUnavailable,
    RetryPolicy,
    call_with_retries,
    get_chat_model,
    provider_status,
)


class ProviderError(Exception):
    def __init__(self, code: int) -> None:
        super().__init__(f"provider returned {code}")
        self.code = code


class Clock:
    """Fake time: sleeping advances the clock, nothing really waits."""

    def __init__(self) -> None:
        self.now = 0.0
        self.sleeps: list[float] = []

    def sleep(self, seconds: float) -> None:
        self.sleeps.append(seconds)
        self.now += seconds

    def policy(self, base_delay_s: float = 1.0, budget_s: float = 20.0) -> RetryPolicy:
        return RetryPolicy(
            base_delay_s=base_delay_s,
            budget_s=budget_s,
            sleep=self.sleep,
            clock=lambda: self.now,
            rand=lambda: 1.0,
        )


def failing(*errors: Exception, result: str = "ok"):  # type: ignore[no-untyped-def]
    remaining = list(errors)

    def call() -> str:
        if remaining:
            raise remaining.pop(0)
        return result

    return call


def test_retries_a_503_then_succeeds() -> None:
    clock = Clock()

    assert call_with_retries(failing(ProviderError(503)), clock.policy()) == "ok"
    assert len(clock.sleeps) == 1


def test_gives_up_after_two_retries_on_503() -> None:
    clock = Clock()

    with pytest.raises(LlmUnavailable) as error:
        call_with_retries(failing(*[ProviderError(503)] * 5), clock.policy())

    assert error.value.reason == "llm_unavailable"
    assert len(clock.sleeps) == 2


def test_backoff_is_exponential() -> None:
    clock = Clock()

    with pytest.raises(LlmUnavailable):
        call_with_retries(failing(*[ProviderError(429)] * 5), clock.policy(base_delay_s=1.0))

    assert clock.sleeps == [1.0, 2.0]  # rand() == 1.0, so full jitter gives the upper bound


@pytest.mark.parametrize("code", [400, 401, 403, 404])
def test_client_errors_are_not_retried(code: int) -> None:
    clock = Clock()

    with pytest.raises(LlmUnavailable) as error:
        call_with_retries(failing(ProviderError(code)), clock.policy())

    assert error.value.reason == "llm_error"
    assert clock.sleeps == []


def test_unknown_errors_are_not_retried() -> None:
    clock = Clock()

    with pytest.raises(LlmUnavailable) as error:
        call_with_retries(failing(RuntimeError("boom")), clock.policy())

    assert error.value.reason == "llm_error"
    assert clock.sleeps == []


def test_stops_when_the_next_wait_would_exceed_the_time_budget() -> None:
    clock = Clock()

    with pytest.raises(LlmUnavailable) as error:
        call_with_retries(
            failing(*[ProviderError(503)] * 5), clock.policy(base_delay_s=1.0, budget_s=1.5)
        )

    assert error.value.reason == "llm_unavailable"
    assert clock.sleeps == [1.0]  # the second wait (2.0 s) would pass the 1.5 s budget


def test_status_is_found_through_a_wrapping_exception() -> None:
    try:
        try:
            raise ProviderError(503)
        except ProviderError as inner:
            raise RuntimeError("wrapped by the client library") from inner
    except RuntimeError as wrapped:
        assert provider_status(wrapped) == 503


def test_get_chat_model_refuses_missing_configuration() -> None:
    with pytest.raises(RuntimeError):
        get_chat_model({"LLM_PROVIDER": "google", "LLM_MODEL": "some-model"})
    with pytest.raises(RuntimeError):
        get_chat_model({"LLM_PROVIDER": "nope", "LLM_MODEL": "m", "GOOGLE_API_KEY": "k"})


def test_get_chat_model_disables_the_library_retries() -> None:
    model = get_chat_model(
        {"LLM_PROVIDER": "google", "LLM_MODEL": "some-model", "GOOGLE_API_KEY": "test-key"}
    )

    assert isinstance(model, ChatGoogleGenerativeAI)
    assert model.max_retries == 0  # our RetryPolicy is the only retry layer
