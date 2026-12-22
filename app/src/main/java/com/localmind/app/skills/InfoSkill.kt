package com.localmind.app.skills

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * InfoSkill - gets information about installed packages
 * Works offline
 */
class InfoSkill : Skill {

    override fun execute(context: Context, *params: Any): Flow<Any> {
        return flow {
            val pm = context.packageManager
            val packages = pm.getInstalledPackages(null)
            emit(mapOf(
                "count" to packages.size,
                "type" to "installed_packages",
                "packages" to packages
            ))
        }
    }
}