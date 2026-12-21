package com.folzy.sonar.core.community

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError

internal class CommunityEqApi(private val client: ApiClient) {
    suspend fun catalog(session: String, before: String?): CommunityEqPage {
        val query = buildList {
            add("limit" to "24")
            if (before != null) add("before" to before)
        }
        val page = client.sendForSession("GET", PATH, CommunityEqPage.serializer(), session, query = query)
        return page.copy(items = page.items.filter { it.snapshot() != null }.distinctBy { it.id })
    }

    suspend fun publish(session: String, draft: CommunityEqPublish): CommunityEqPreset =
        client.sendForSession(
            "POST", PATH, CommunityEqPreset.serializer(), session,
            body = ApiClient.encode(CommunityEqPublish.serializer(), draft),
        ).also { if (it.snapshot() == null || !it.mine) throw ApiError.badResponse }

    suspend fun snapshot(session: String, id: String): CommunityEqSnapshot {
        require(CommunityEqRules.id(id))
        return client.sendForSession("GET", "$PATH/$id", CommunityEqPreset.serializer(), session)
            .takeIf { it.id == id }?.snapshot() ?: throw ApiError.badResponse
    }

    suspend fun unpublish(session: String, id: String) {
        require(CommunityEqRules.id(id))
        client.callForSession("DELETE", "$PATH/$id", session)
    }

    private companion object {
        const val PATH = "community/eq-presets"
    }
}
