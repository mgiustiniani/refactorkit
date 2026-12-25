@functional-requirement
Feature: Inspect main compile dependency cycles in an opened project
  Requirement: REQ-PROJECT-ARCHITECTURE-DEPENDENCY-CYCLES-001
  ARC42 owns integrated architecture and qualification in docs/arc42/04-solution-strategy.adoc.
  Cycle findings describe the selected provider's captured main compile edges.
  A partial model or a superseded snapshot cannot certify an empty graph.

  @partial
  @REQ-PROJECT-ARCHITECTURE-DEPENDENCY-CYCLES-001#reports-cycles-in-the-selected-main-compile-graph
  Scenario Outline: Reports cycles in the selected main compile graph
    Given an isolated build with "<graph>" module dependencies
    When the client inspects the opened project using "<authority>" build model evidence
    Then the inspection returns "<outcome>" and preserves project files and transaction state

    Examples:
      | graph               | authority          | outcome                         |
      | main compile cycles | explicitly synced  | :api,:service;:audit,:cache     |
      | test return edge    | explicitly synced  | no cycles                       |
      | Maven reactor       | effective Maven    | no cycles                       |
      | main compile cycles | declarative Gradle | architecture.buildModelPartial  |
      | main compile cycles | superseded snapshot | architecture.snapshotStale      |
      | Maven reactor       | unknown provider   | architecture.buildModelNotFound |

  @partial
  @REQ-PROJECT-ARCHITECTURE-DEPENDENCY-CYCLES-001#mcp-and-daemon-inspect-the-same-saved-provider
  Scenario Outline: MCP and daemon inspect the same saved provider
    Given an isolated build with "<graph>" module dependencies
    When MCP and the daemon inspect the saved graph with "<authority>" authority
    Then both transports agree on "<outcome>" and preserve project files and transaction state

    Examples:
      | graph                  | authority      | outcome                         |
      | Maven cyclic reactor   | current        | api,service                     |
      | Maven reactor          | current        | no cycles                       |
      | unexecuted Gradle build| current        | architecture.buildModelPartial  |
      | Maven reactor          | build drift    | architecture.snapshotStale      |
      | Maven reactor          | unknown        | architecture.buildModelNotFound |
      | Maven reactor          | malformed      | invalid params                  |

  @partial
  @REQ-PROJECT-ARCHITECTURE-DEPENDENCY-CYCLES-001#cli-inspects-the-same-saved-provider
  Scenario Outline: CLI inspects the same saved provider
    Given an isolated build with "<graph>" module dependencies
    When the CLI and the daemon inspect the saved graph with "<authority>" authority
    Then both transports agree on "<outcome>" and preserve project files and transaction state

    Examples:
      | graph                   | authority     | outcome                          |
      | Maven cyclic reactor    | automatic     | api,service                      |
      | Maven reactor           | current       | no cycles                        |
      | unexecuted Gradle build | current       | architecture.buildModelPartial   |
      | Maven reactor           | build drift   | architecture.snapshotStale       |
      | Maven reactor           | unknown       | architecture.buildModelNotFound  |
      | Maven reactor           | malformed     | invalid params                   |

  @partial
  @REQ-PROJECT-ARCHITECTURE-DEPENDENCY-CYCLES-001#dependency-cycles-recapture-the-external-maven-parent
  Scenario Outline: Dependency cycles recapture the external Maven parent
    The saved reactor uses a parent in an explicitly selected local Maven repository.
    The client inspects the same opened workspace without refreshing or reopening it.
    Given an isolated build with "Maven cached parent" module dependencies
    When the client inspects the opened project using "<authority>" build model evidence
    Then the inspection returns "<outcome>" and preserves project files and transaction state

    Examples:
      | authority               | outcome                     |
      | retained external input | no cycles                   |
      | changed external parent | architecture.snapshotStale  |
      | removed external parent | architecture.snapshotStale  |

  @partial
  @REQ-PROJECT-ARCHITECTURE-DEPENDENCY-CYCLES-001#dependency-cycle-scans-revalidate-a-shared-maven-artifact
  Scenario Outline: Dependency cycle scans revalidate a shared Maven artifact
    Both modules use the same local repository JAR.
    Each inspection captures that artifact independently of its previous metadata.
    Given an isolated build with "Maven shared artifact" module dependencies
    When the client inspects the opened project using "<authority>" build model evidence
    Then the inspection returns "<outcome>" and preserves project files and transaction state

    Examples:
      | authority                    | outcome                    |
      | retained shared artifact     | no cycles                  |
      | different same-size artifact | architecture.snapshotStale |
      | removed shared artifact      | architecture.snapshotStale |
