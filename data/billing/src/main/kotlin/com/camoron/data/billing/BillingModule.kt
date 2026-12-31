package com.camoron.data.billing

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.dataStoreFile
import com.camoron.domain.repository.PurchaseRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal abstract class BillingModule {

    @Binds
    @Singleton
    abstract fun bindPurchaseRepository(impl: PlayBillingRepository): PurchaseRepository

    companion object {
        @Provides
        @Singleton
        fun purchaseStore(@ApplicationContext context: Context): DataStore<StoredPurchase> =
            DataStoreFactory.create(StoredPurchaseSerializer) { context.dataStoreFile("purchase.json") }
    }
}
