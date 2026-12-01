package org.hotwordtest

/** Models proposed evidence claims without changing the production grouping or picking an owner for old conflicts. */
internal class ReferenceOwnershipShadow {
    enum class Admission { INDEPENDENT, SAME_OWNER_REUSE, OTHER_OWNER_CONFLICT }
    data class Claim(val owner: String, val support: SpeakerEvidenceGroups.Support, val confirmed: Boolean)
    data class State(val claims: List<Claim>, val aliases: Map<String, String>)

    private val claims = mutableListOf<Claim>()
    private val aliases = linkedMapOf<String, String>()

    private fun sourceKey(source: String) = FileSourceIdentity.diagnosticId(source) ?: source
    private fun resolved(owner: String) = aliases[owner] ?: owner

    fun reserve(owner: String, support: SpeakerEvidenceGroups.Support): Admission {
        require(owner.isNotBlank() && support.source.isNotBlank() && support.start >= 0 && support.end > support.start)
        val otherClaims = claims.filter {
            sourceKey(it.support.source) == sourceKey(support.source) &&
                it.support.start < support.end && support.start < it.support.end
        }
        val canonicalOwner = resolved(owner)
        if (otherClaims.any { resolved(it.owner) != canonicalOwner }) return Admission.OTHER_OWNER_CONFLICT
        if (otherClaims.isNotEmpty()) return Admission.SAME_OWNER_REUSE
        claims.add(Claim(canonicalOwner, support, confirmed = canonicalOwner.startsWith("S")))
        return Admission.INDEPENDENT
    }

    fun promote(owner: String, identity: String) {
        require(identity.startsWith("S") && owner != identity && resolved(owner) in setOf(owner, identity))
        for (index in claims.indices) {
            val claim = claims[index]
            if (claim.owner == owner) claims[index] = claim.copy(owner = identity, confirmed = true)
        }
        aliases[owner] = identity
    }

    fun cancel(owner: String) {
        claims.removeAll { it.owner == resolved(owner) && !it.confirmed }
    }

    fun snapshot() = State(claims.toList(), aliases.toMap())

    fun restore(state: State) {
        claims.clear()
        claims.addAll(state.claims)
        aliases.clear()
        aliases.putAll(state.aliases)
    }
}
