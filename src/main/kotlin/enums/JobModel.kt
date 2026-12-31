package nb.api.enums

// Visible entries from "codex debug models". Keep the API list and validation in sync.
internal enum class JobModel(val slug: String, maximum: ReasoningEffort = ReasoningEffort.ULTRA) {
    ASTRA_63("gpt-6.3-astra", ReasoningEffort.PERSISTENT),
    ASTRA_62("gpt-6.2-astra"),
    SOL_62("gpt-6.2-sol"),
    TERRA_61("gpt-6.1-terra"),
    SOL_61("gpt-6.1-sol"),
    ASTRA_6("gpt-6-astra"),
    SOL_6("gpt-6-sol"),
    LUNA_6("gpt-6-luna", ReasoningEffort.MAX),
    LUNA_56("gpt-5.6-luna", ReasoningEffort.MAX);

    val efforts = ReasoningEffort.entries.take(maximum.ordinal + 1).map { it.name.lowercase() }
}
