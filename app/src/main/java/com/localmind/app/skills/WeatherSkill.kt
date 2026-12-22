package com.localmind.app.skills

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONObject

/**
 * WeatherSkill - gets current weather for a location
 * Uses Android's network operations (requires internet)
 */
class WeatherSkill : Skill {

    private val apiUrl = "https://wttr.in/%s?format=j1"

    override fun execute(context: Context, *params: Any): Flow<Any> {
        return flow {
            val location = params.firstOrNull() as? String ?: throw IllegalArgumentException("Location required")
            if (location.isBlank()) throw IllegalArgumentException("Location cannot be empty")

            // Use web request to get weather
            val result = flow {
                // In a real implementation, this would make a network request
                // For now, we'll simulate with a mock response
                val mockResponse = """
                {
                    "current_condition": [
                        {
                            "temp_C": "22",
                            "weatherDesc": [
                                {"value": "Partly cloudy"}
                            ],
                            "feelslike_C": "21",
                            "humidity": 65,
                            "windspeed_kph": 15
                        }
                    ]
                }
                """.trimIndent()

                emit( JSONObject(mockResponse) )
            }
        }
    }
}