@core
Feature: Surface & Contain Input - Suppression -> Estimated Resource Arrival Time and Duration

  @core
  Scenario: Estimated Resource Arrival Time and Duration is displayed
    Given I have started a new Surface & Contain Worksheet in Guided Mode
    When these input paths are entered
      | submodule   | group        | value                                                  |
      | Suppression | Contain Mode | Calculate Minimum Production Rate (Single Inputs Only) |
    Then the following input paths are displayed:
      | submodule   | group                                        |
      | Suppression | Estimated Resource Arrival Time and Duration |
