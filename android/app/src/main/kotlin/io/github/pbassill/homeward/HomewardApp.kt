package io.github.pbassill.homeward

import android.app.Application
import android.content.Context
import io.github.pbassill.homeward.contract.GraphOwner
import io.github.pbassill.homeward.store.KeystoreVault

class HomewardApp : Application(), GraphOwner {
    override val graph by lazy { AppGraph(this, KeystoreVault()) }

    override fun onCreate() {
        super.onCreate()
        graph.onProcessStart()
    }
}

/** For the foundation's own services and receivers. Features use `context.graph`. */
internal val Context.appGraph: AppGraph get() = (applicationContext as HomewardApp).graph
