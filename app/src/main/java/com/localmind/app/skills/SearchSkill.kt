package com.localmind.app.skills

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * SearchSkill - searches the web using Android's search intent
 * Works on device with internet
 */
class SearchSkill : Skill {

    override fun execute(context: Context, *params: Any): Flow<Any> {
        return flow {
            val query = params.firstOrNull() as? String ?: throw IllegalArgumentException("Missing query")
            if (query.isBlank()) throw IllegalArgumentException("Query cannot be empty")

            // Launch web search intent
            val intent = android.content.Intent(
                android.content.Intent.ACTION_SEARCH,
                android.net.Uri.parse("https://www.google.com/search?q=" + android.net.Uri.encode(query))
            )
            context.startActivity(intent)

            emit(mapOf(
                "type" to "search",
                "query" to query
            ))
        }
    }
}