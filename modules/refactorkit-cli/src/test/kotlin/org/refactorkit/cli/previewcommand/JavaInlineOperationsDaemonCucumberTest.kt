package org.refactorkit.cli.previewcommand

import io.cucumber.junit.platform.engine.Constants.FILTER_TAGS_PROPERTY_NAME
import io.cucumber.junit.platform.engine.Constants.GLUE_PROPERTY_NAME
import io.cucumber.junit.platform.engine.Constants.PLUGIN_PROPERTY_NAME
import org.junit.platform.suite.api.ConfigurationParameter
import org.junit.platform.suite.api.IncludeEngines
import org.junit.platform.suite.api.SelectClasspathResource
import org.junit.platform.suite.api.Suite

@Suite
@IncludeEngines("cucumber")
@SelectClasspathResource("java-inline-variable-daemon-preview.feature")
@SelectClasspathResource("java-inline-constant.feature")
@ConfigurationParameter(
    key = FILTER_TAGS_PROPERTY_NAME,
    value = "@REQ-JAVA-INLINE-VARIABLE-LITERAL-001#daemon-inline-variable-preview-apply-and-rollback or " +
        "@REQ-JAVA-INLINE-CONSTANT-001#daemon-inline-constant-preview-apply-and-rollback or " +
        "@REQ-JAVA-INLINE-CONSTANT-001#inline-a-private-static-final-integer-literal-through-managed-java-surfaces",
)
@ConfigurationParameter(key = GLUE_PROPERTY_NAME, value = "org.refactorkit.cli.previewcommand")
@ConfigurationParameter(key = PLUGIN_PROPERTY_NAME, value = "pretty, json:build/reports/cucumber/java-inline-operations-daemon.json")
class JavaInlineOperationsDaemonCucumberTest

