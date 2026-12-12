package org.refactorkit.cli.packagedmavenmodulerename

internal data class LauncherOracle(val posixMode: String, val sha256: String)

internal object QualifiedLauncherOracles {
    private val v080 = mapOf(
        "refactorkit" to LauncherOracle("0755", "a438949e5d2eac728e22c6d7591f634983c7c332e90b77700b9a4086e2caa1a6"),
        "refactorkit-daemon" to LauncherOracle("0755", "174b20f9d998cf6fd1da77ed7e261616a7a35507d35cef4e0eee2c62cb042355"),
        "refactorkit-mcp" to LauncherOracle("0755", "cf913e7de7abe6bd4eeafc78cbbb5fbdf66d9dac7e997b06d0245f90b992685c"),
    )

    fun select(version: String, historical: Map<String, LauncherOracle>): Map<String, LauncherOracle> =
        when (version) {
            "0.7.0", "0.7.0-SNAPSHOT" -> historical
            "0.8.0" -> v080
            else -> throw IllegalArgumentException("Unqualified launcher oracle version: $version")
        }
}
