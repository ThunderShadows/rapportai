"use strict";

const $ = (id) => {
  const element = document.getElementById(id);
  if (!element) {
    throw new Error(`missing #${id}`);
  }
  return element;
};

function setStatus(id, value) {
  const element = $(id);
  element.textContent = value;
  element.dataset.state = value === "ok" || value === "up" ? "up" : "down";
}

async function refreshHealth() {
  try {
    const response = await fetch("/api/v1/demo/health");
    if (!response.ok) {
      throw new Error("health");
    }
    const body = await response.json();
    setStatus("agent-status", body.agent);
    setStatus("support-core-status", body.support_core);
  } catch {
    setStatus("agent-status", "down");
    setStatus("support-core-status", "down");
  }
}

function showError(id, message) {
  const element = $(id);
  element.hidden = false;
  element.textContent = message;
}

function formatMoney(cents, currency) {
  return `${currency} ${(cents / 100).toFixed(2)}`;
}

let loadedCustomerId = "";

async function lookup(customerId) {
  $("lookup-error").hidden = true;
  $("account").hidden = true;
  loadedCustomerId = "";
  const id = customerId.trim();
  if (!id) {
    showError("lookup-error", "Enter a customer id.");
    return;
  }
  let response;
  try {
    response = await fetch(`/api/v1/demo/account/${encodeURIComponent(id)}`);
  } catch {
    showError("lookup-error", "The console could not reach the agent.");
    return;
  }
  if (response.status === 404) {
    showError("lookup-error", "No customer matches that id.");
    return;
  }
  if (response.status === 422) {
    showError("lookup-error", "That id is not a valid UUID.");
    return;
  }
  if (!response.ok) {
    showError("lookup-error", "The account could not be loaded.");
    return;
  }
  const body = await response.json();
  loadedCustomerId = body.customer.id;
  renderAccount(body);
}

function renderAccount(body) {
  $("account").hidden = false;
  $("customer-name").textContent = body.customer.name;
  $("customer-email").textContent = body.customer.email;
  const plans = $("plans");
  plans.replaceChildren();
  for (const subscription of body.subscriptions) {
    const item = document.createElement("li");
    item.dataset.testid = "plan";
    item.dataset.planCode = subscription.planCode;
    item.textContent = `${subscription.planName} (${subscription.planCode}) · ${subscription.status} · ${formatMoney(subscription.priceCents, subscription.currency)}`;
    plans.appendChild(item);
  }
  const orders = $("orders");
  orders.replaceChildren();
  for (const order of body.orders) {
    const row = document.createElement("tr");
    appendCell(row, order.id, "order-id");
    appendCell(row, order.status, "order-status");
    appendCell(row, formatMoney(order.amountCents, order.currency), "order-amount", order.amountCents);
    orders.appendChild(row);
  }
}

function appendCell(row, text, testId, cents) {
  const cell = document.createElement("td");
  cell.dataset.testid = testId;
  if (cents !== undefined) {
    cell.dataset.cents = String(cents);
  }
  cell.textContent = text;
  row.appendChild(cell);
}

async function investigate(text) {
  $("ticket-error").hidden = true;
  $("ticket-result").hidden = true;
  if (!loadedCustomerId) {
    showError("ticket-error", "Look up a customer before running a ticket.");
    return;
  }
  if (!text.trim()) {
    showError("ticket-error", "Enter the ticket text.");
    return;
  }
  let response;
  try {
    response = await fetch("/api/v1/tickets/run", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        ticket_id: "T-CONSOLE",
        customer_id: loadedCustomerId,
        text: text.trim(),
      }),
    });
  } catch {
    showError("ticket-error", "The console could not reach the agent.");
    return;
  }
  if (!response.ok) {
    showError("ticket-error", "The investigation could not be run.");
    return;
  }
  renderTicket(await response.json());
}

function renderTicket(body) {
  $("ticket-result").hidden = false;
  $("ticket-outcome").textContent = body.outcome;
  $("handoff-reason").textContent = body.handoff_reason ?? "";
  $("customer-reply").textContent = body.draft ? body.draft.customer_reply : body.answer;
  $("findings").textContent = body.draft ? body.draft.findings : "";
  const actions = $("actions");
  actions.replaceChildren();
  if (!body.draft) {
    return;
  }
  if (body.draft.recommended_actions.length === 0) {
    const empty = document.createElement("li");
    empty.dataset.testid = "no-actions";
    empty.textContent = "No action recommended.";
    actions.appendChild(empty);
    return;
  }
  for (const action of body.draft.recommended_actions) {
    const item = document.createElement("li");
    item.dataset.testid = "recommended-action";
    item.dataset.action = action.action;
    item.dataset.needsApproval = String(action.needs_approval);
    const approval = action.needs_approval ? "Approval required" : "Automatic";
    item.textContent = `${action.action} · ${approval}`;
    actions.appendChild(item);
  }
}

document.addEventListener("DOMContentLoaded", () => {
  void refreshHealth();
  document.querySelectorAll("[data-customer-id]").forEach((button) => {
    button.addEventListener("click", () => {
      const id = button.getAttribute("data-customer-id") ?? "";
      $("customer-id").value = id;
      void lookup(id);
    });
  });
  $("lookup-form").addEventListener("submit", (event) => {
    event.preventDefault();
    void lookup($("customer-id").value);
  });
  $("ticket-form").addEventListener("submit", (event) => {
    event.preventDefault();
    void investigate($("ticket-text").value);
  });
});
