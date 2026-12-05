Feature: Session-scoped account reads
  The system of record returns only the session customer's data, and that data matches the database.

  Scenario: The session customer can read their own profile
    When the client reads "/api/v1/me/customer" as "00000000-0000-4000-8000-000000000101"
    Then the status is 200
    And the json field "email" is "priya.shah@example.com"
    And the customer row "00000000-0000-4000-8000-000000000101" has email "priya.shah@example.com"

  Scenario: A missing service key is rejected
    When the client reads "/api/v1/me/customer" as "00000000-0000-4000-8000-000000000101" without a service key
    Then the status is 401
    And the response is a problem document

  Scenario: A cross-tenant order read is forbidden and leaves ownership unchanged
    When the client reads "/api/v1/me/orders/00000000-0000-4000-8000-000000000404" as "00000000-0000-4000-8000-000000000101"
    Then the status is 403
    And order "00000000-0000-4000-8000-000000000404" belongs to "00000000-0000-4000-8000-000000000102"
