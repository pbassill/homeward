package io.github.pbassill.homeward.guard

import android.app.admin.DevicePolicyManager
import android.content.Context
import io.github.pbassill.homeward.contract.DeviceOwnership

class SystemOwnership(private val context: Context) : DeviceOwnership {
    private val policy = context.getSystemService(DevicePolicyManager::class.java)

    override fun isDeviceOwner(): Boolean = policy.isDeviceOwnerApp(context.packageName)
}
