# language: en
@REQ-JAVA-MAVEN-MODULE-RENAME-PACKAGED-001
@REQ-JAVA-MAVEN-MODULE-RENAME-PACKAGED-001#select-versioned-packaged-launcher-identities
Feature: Select packaged Maven module rename launcher identities by release

  Scenario: Select versioned packaged launcher identities
    Given the published 0.7 Maven rename launcher identities remain frozen
    When the Maven rename qualification selects launcher identities for version "0.8.0"
    Then it expects the independently recorded 0.8 launchers and refuses an unknown version
