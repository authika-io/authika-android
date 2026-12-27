package io.authika.android.sample

import android.app.Application
import io.authika.android.KeystoreVault
import io.authika.android.SystemBrowser
import io.authika.android.core.AuthikaClient
import io.authika.android.core.Realm

/** Holds the one client of the process, so that sign-in outlives the activity. */
class SampleApplication : Application() {
    val client by lazy { AuthikaClient(Realm.EAST, SystemBrowser(this), KeystoreVault(this, Realm.EAST)) }
}
