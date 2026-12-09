Feature: Synchronize a contribution and its original takes

  Scenario: Network retries preserve one submission and three takes
    Given a contributor ready to synchronize an offline draft
    When the phone creates the contribution and retries the same draft
    And the phone uploads each of the three takes twice
    And the phone submits and retries with the same version
    Then the contribution is submitted and contains exactly three takes
