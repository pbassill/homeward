package io.github.pbassill.homeward.guard

import android.app.admin.DeviceAdminReceiver

/**
 * Device Owner is given to this class by name when a child phone is set up. Never rename or move it:
 * a phone that is already set up would lose its protection on update.
 */
class AdminReceiver : DeviceAdminReceiver()
