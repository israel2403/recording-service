package mx.edu.orizaba.nahuatlcorpus.recording.integration.contribution

import org.junit.platform.suite.api.ConfigurationParameter
import org.junit.platform.suite.api.IncludeEngines
import org.junit.platform.suite.api.SelectPackages
import org.junit.platform.suite.api.Suite

@Suite
@IncludeEngines("cucumber")
@SelectPackages("features.contribution")
@ConfigurationParameter(
    key = "cucumber.glue",
    value = "mx.edu.orizaba.nahuatlcorpus.recording.integration.contribution",
)
class ContributionCucumberIT
