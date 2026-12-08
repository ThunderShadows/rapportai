"""LLM factory and retry policy: retry only 429/503, bounded, never retry client errors."""

import logging

import httpx2  # openai 3.x builds its errors on httpx2
import openai
import pytest
from langchain_google_genai import ChatGoogleGenerativeAI
from langchain_xai import ChatXAI

from agent_service.agent.llm import (
    LLM_REQUEST_TIMEOUT_S,
    LlmUnavailable,
    RetryPolicy,
    call_with_retries,
    get_chat_model,
    get_fallback_chat_model,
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


# --- xAI (Grok) provider -------------------------------------------------------------------

XAI_ENV = {"LLM_PROVIDER": "xai", "LLM_MODEL": "grok-test", "XAI_API_KEY": "test-key"}
XAI_REQUEST = httpx2.Request("POST", "https://api.x.ai/v1/chat/completions")


def xai_status_error(cls: type[openai.APIStatusError], status: int) -> openai.APIStatusError:
    response = httpx2.Response(status, request=XAI_REQUEST)
    return cls(f"status {status}", response=response, body=None)


def test_xai_refuses_to_start_without_its_key() -> None:
    with pytest.raises(RuntimeError):
        get_chat_model({"LLM_PROVIDER": "xai", "LLM_MODEL": "grok-test"})


def test_xai_model_uses_our_retry_policy_and_an_explicit_timeout() -> None:
    model = get_chat_model(XAI_ENV)

    assert isinstance(model, ChatXAI)
    assert model.model_name == "grok-test"  # never the library's built-in default model
    assert model.max_retries == 0
    assert model.request_timeout == LLM_REQUEST_TIMEOUT_S


def test_real_xai_rate_limit_error_is_retried() -> None:
    clock = Clock()
    error = xai_status_error(openai.RateLimitError, 429)

    assert call_with_retries(failing(error), clock.policy()) == "ok"
    assert len(clock.sleeps) == 1


def test_real_xai_bad_request_is_not_retried() -> None:
    clock = Clock()

    with pytest.raises(LlmUnavailable) as error:
        call_with_retries(failing(xai_status_error(openai.BadRequestError, 400)), clock.policy())

    assert error.value.reason == "llm_error"
    assert clock.sleeps == []


@pytest.mark.parametrize(
    "error",
    [
        openai.APITimeoutError(request=XAI_REQUEST),
        httpx2.ReadTimeout("slow"),
        TimeoutError("slow"),
        xai_status_error(openai.InternalServerError, 502),
        xai_status_error(openai.InternalServerError, 503),
        xai_status_error(openai.InternalServerError, 504),
    ],
)
def test_timeouts_and_gateway_errors_are_transient(error: Exception) -> None:
    clock = Clock()

    assert call_with_retries(failing(error), clock.policy()) == "ok"
    assert len(clock.sleeps) == 1


def test_a_500_is_not_transient() -> None:
    clock = Clock()

    with pytest.raises(LlmUnavailable) as error:
        call_with_retries(
            failing(xai_status_error(openai.InternalServerError, 500)), clock.policy()
        )

    assert error.value.reason == "llm_error"
    assert clock.sleeps == []


def test_one_call_timeout_for_both_providers_fits_twice_in_the_step_budget() -> None:
    google = get_chat_model(
        {"LLM_PROVIDER": "google", "LLM_MODEL": "some-model", "GOOGLE_API_KEY": "test-key"}
    )
    xai = get_chat_model(XAI_ENV)

    assert isinstance(google, ChatGoogleGenerativeAI)
    assert isinstance(xai, ChatXAI)
    assert google.timeout == LLM_REQUEST_TIMEOUT_S == xai.request_timeout == 15.0
    assert RetryPolicy().budget_s == 40.0
    assert 2 * LLM_REQUEST_TIMEOUT_S < RetryPolicy().budget_s  # primary + fallback fit


def test_no_fallback_configured_means_none() -> None:
    assert get_fallback_chat_model({"LLM_PROVIDER": "google", "LLM_MODEL": "m"}) is None


def test_half_configured_fallback_refuses_to_start() -> None:
    with pytest.raises(RuntimeError):
        get_fallback_chat_model({"LLM_FALLBACK_PROVIDER": "xai"})
    with pytest.raises(RuntimeError):  # configured, but its key is missing
        get_fallback_chat_model({"LLM_FALLBACK_PROVIDER": "xai", "LLM_FALLBACK_MODEL": "grok-test"})


def test_configured_fallback_builds_that_provider_with_our_settings() -> None:
    result = get_fallback_chat_model(
        {"LLM_FALLBACK_PROVIDER": "xai", "LLM_FALLBACK_MODEL": "grok-test", "XAI_API_KEY": "k"}
    )

    assert result is not None
    model, name = result
    assert isinstance(model, ChatXAI)
    assert name == "xai/grok-test"
    assert model.max_retries == 0


def test_non_transient_errors_log_class_and_status_but_not_the_message(
    caplog: pytest.LogCaptureFixture,
) -> None:
    error = xai_status_error(openai.InternalServerError, 500)  # its message is "status 500"

    with caplog.at_level(logging.WARNING, logger="agent_service.agent.llm"):
        with pytest.raises(LlmUnavailable):
            call_with_retries(failing(error), Clock().policy())

    assert "InternalServerError" in caplog.text
    assert "status=500" in caplog.text
    assert "status 500" not in caplog.text  # provider messages may echo request data


def test_transient_errors_are_not_logged_as_failures(caplog: pytest.LogCaptureFixture) -> None:
    with caplog.at_level(logging.WARNING, logger="agent_service.agent.llm"):
        call_with_retries(failing(ProviderError(503)), Clock().policy())

    assert caplog.text == ""
