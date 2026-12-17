/*
 *  Copyright (C) 2023  WirelessAlien <https://github.com/WirelessAlien>
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.wirelessalien.zipxtract.helper

import android.app.Activity
import android.content.Context
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.queryProductDetails
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.data.PurchaseStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

import java.util.concurrent.atomic.AtomicBoolean

fun ProductDetails.primaryOneTimeOffer(): ProductDetails.OneTimePurchaseOfferDetails? =
    oneTimePurchaseOfferDetailsList
        ?.minByOrNull { it.priceAmountMicros }
        ?: @Suppress("DEPRECATION") oneTimePurchaseOfferDetails

class BillingHelper(
    private val context: Context,
    private val coroutineScope: CoroutineScope,
    private val onPurchaseFinished: (PurchaseStatus, String?) -> Unit
) : PurchasesUpdatedListener {

    private val appContext = context.applicationContext
    private lateinit var billingClient: BillingClient
    @Volatile
    private var isConnected = false

    companion object {
        const val TAG = "BillingHelper"
        const val TIER_10_PRODUCT_ID = "com.wirelessalien.zipxtract.support.10"
        const val TIER_20_PRODUCT_ID = "com.wirelessalien.zipxtract.support.20"
        const val TIER_30_PRODUCT_ID = "com.wirelessalien.zipxtract.support.30"
        val SUPPORT_PRODUCT_IDS = listOf(
            TIER_10_PRODUCT_ID,
            TIER_20_PRODUCT_ID,
            TIER_30_PRODUCT_ID
        )

        private const val PREF_FILE = "billing_prefs"
        private const val KEY_HAS_PURCHASE = "has_purchase"
        private const val KEY_LAST_CHECK_TIME = "last_check_time"
        private const val CACHE_VALIDITY_MILLIS = 12 * 60 * 60 * 1000L // 12 hours
        private const val PREF_USER_HAS_ACTIVE_PURCHASE = "user_has_active_purchase"
    }

    init {
        setupBillingClient()
    }

    private fun setupBillingClient() {
        billingClient = BillingClient.newBuilder(appContext)
            .setListener(this)
            .enablePendingPurchases(
                PendingPurchasesParams.newBuilder().enableOneTimeProducts().build()
            )
            .enableAutoServiceReconnection()
            .build()
    }

    fun startConnection(onConnected: (Boolean) -> Unit) {
        val callbackInvoked = AtomicBoolean(false)
        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(billingResult: BillingResult) {
                if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                    isConnected = true
                    if (callbackInvoked.compareAndSet(false, true)) {
                        onConnected(true)
                    }
                } else {
                    isConnected = false
                    if (callbackInvoked.compareAndSet(false, true)) {
                        onConnected(false)
                    }
                }
            }

            override fun onBillingServiceDisconnected() {
                isConnected = false
            }
        })
    }

    fun endConnection() {
        if (::billingClient.isInitialized) {
            val state = billingClient.connectionState
            if (isConnected ||
                billingClient.isReady ||
                state == BillingClient.ConnectionState.CONNECTING ||
                state == BillingClient.ConnectionState.CONNECTED
            ) {
                billingClient.endConnection()
            }
        }
        isConnected = false
    }

    private fun savePurchaseStatus(hasPurchase: Boolean) {
        val prefs = appContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        prefs.edit {
            putBoolean(KEY_HAS_PURCHASE, hasPurchase)
            putLong(KEY_LAST_CHECK_TIME, System.currentTimeMillis())
        }
        PreferenceManager.getDefaultSharedPreferences(appContext).edit {
            putBoolean(PREF_USER_HAS_ACTIVE_PURCHASE, hasPurchase)
        }
    }

    private fun checkLocalPurchaseStatus(): PurchaseStatus {
        val prefs = appContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val hasPurchase = prefs.getBoolean(KEY_HAS_PURCHASE, false)
        val lastCheckTime = prefs.getLong(KEY_LAST_CHECK_TIME, 0)

        val elapsed = System.currentTimeMillis() - lastCheckTime
        val isCacheValid = elapsed in 0 until CACHE_VALIDITY_MILLIS
        if (!isCacheValid) return PurchaseStatus.Error

        return if (hasPurchase) {
            PurchaseStatus.Purchased()
        } else {
            PurchaseStatus.NotPurchased
        }
    }

    fun queryProducts(onProductsLoaded: (List<ProductDetails>) -> Unit) {
        if (!isConnected || !billingClient.isReady) {
            onProductsLoaded(emptyList())
            return
        }

        coroutineScope.launch {
            val productList = SUPPORT_PRODUCT_IDS.map { productId ->
                QueryProductDetailsParams.Product.newBuilder()
                    .setProductId(productId)
                    .setProductType(BillingClient.ProductType.INAPP)
                    .build()
            }

            val params = QueryProductDetailsParams.newBuilder()
                .setProductList(productList)
                .build()

            val result = billingClient.queryProductDetails(params)
            if (result.billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                val sorted = (result.productDetailsList ?: emptyList())
                    .sortedBy { it.primaryOneTimeOffer()?.priceAmountMicros ?: 0L }
                onProductsLoaded(sorted)
            } else {
                onProductsLoaded(emptyList())
            }
        }
    }

    fun checkPurchases(hasRetried: Boolean = false, onResult: (PurchaseStatus) -> Unit) {
        if (!isConnected || !billingClient.isReady) {
            if (hasRetried) {
                val cachedStatus = checkLocalPurchaseStatus()
                if (cachedStatus is PurchaseStatus.Purchased) {
                    onResult(cachedStatus)
                } else {
                    onResult(PurchaseStatus.Error)
                }
                return
            }
            startConnection { success ->
                if (success) {
                    checkPurchases(hasRetried = true, onResult = onResult)
                } else {
                    val cachedStatus = checkLocalPurchaseStatus()
                    if (cachedStatus is PurchaseStatus.Purchased) {
                        onResult(cachedStatus)
                    } else {
                        onResult(PurchaseStatus.Error)
                    }
                }
            }
            return
        }

        val paramsInApp = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.INAPP)
            .build()

        billingClient.queryPurchasesAsync(paramsInApp) { resultInApp, purchasesInApp ->
            var purchasedProductId: String? = null
            var isPending = false
            val purchasesToAcknowledge = mutableListOf<Purchase>()

            if (resultInApp.responseCode == BillingClient.BillingResponseCode.OK) {
                for (purchase in purchasesInApp) {
                    val matchedId = purchase.products.firstOrNull { it in SUPPORT_PRODUCT_IDS }
                    if (matchedId != null) {
                        if (purchase.purchaseState == Purchase.PurchaseState.PURCHASED) {
                            if (purchasedProductId == null) {
                                purchasedProductId = matchedId
                            }
                            if (!purchase.isAcknowledged) {
                                purchasesToAcknowledge.add(purchase)
                            }
                        } else if (purchase.purchaseState == Purchase.PurchaseState.PENDING) {
                            isPending = true
                        }
                    }
                }
            } else {
                val status = checkLocalPurchaseStatus()
                if (status is PurchaseStatus.Purchased) {
                    onResult(status)
                } else {
                    onResult(PurchaseStatus.Error)
                }
                return@queryPurchasesAsync
            }

            if (purchasedProductId != null) {
                acknowledgeAllPurchases(purchasesToAcknowledge) { acknowledged ->
                    if (acknowledged) {
                        savePurchaseStatus(true)
                        onResult(PurchaseStatus.Purchased(purchasedProductId))
                    } else {
                        onResult(PurchaseStatus.Error)
                    }
                }
            } else if (isPending) {
                onResult(PurchaseStatus.Pending)
            } else {
                savePurchaseStatus(false)
                onResult(PurchaseStatus.NotPurchased)
            }
        }
    }

    fun launchBillingFlow(activity: Activity, productDetails: ProductDetails) {
        val offerToken = productDetails.primaryOneTimeOffer()?.offerToken
        val paramsBuilder = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(productDetails)
        if (!offerToken.isNullOrEmpty()) {
            paramsBuilder.setOfferToken(offerToken)
        }
        val productDetailsParamsList = listOf(paramsBuilder.build())

        val billingFlowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(productDetailsParamsList)
            .build()

        val result = billingClient.launchBillingFlow(activity, billingFlowParams)
        if (result.responseCode != BillingClient.BillingResponseCode.OK) {
            onPurchaseFinished(PurchaseStatus.Error, result.debugMessage.ifBlank { null })
        }
    }

    override fun onPurchasesUpdated(
        billingResult: BillingResult,
        purchases: MutableList<Purchase>?
    ) {
        when (billingResult.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                if (purchases == null) return
                val matchingPurchases = purchases.filter { purchase ->
                    purchase.products.any { it in SUPPORT_PRODUCT_IDS }
                }
                val purchasedItems = matchingPurchases.filter {
                    it.purchaseState == Purchase.PurchaseState.PURCHASED
                }
                if (purchasedItems.isNotEmpty()) {
                    handlePurchases(purchasedItems)
                } else if (matchingPurchases.any { it.purchaseState == Purchase.PurchaseState.PENDING }) {
                    onPurchaseFinished(PurchaseStatus.Pending, null)
                }
            }
            BillingClient.BillingResponseCode.USER_CANCELED -> {
                onPurchaseFinished(
                    PurchaseStatus.NotPurchased,
                    appContext.getString(R.string.purchase_canceled)
                )
            }
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> {
                checkPurchases { status ->
                    onPurchaseFinished(status, null)
                }
            }
            else -> {
                onPurchaseFinished(PurchaseStatus.Error, billingResult.debugMessage.ifBlank { null })
            }
        }
    }

    private fun handlePurchases(purchases: List<Purchase>) {
        val unacknowledged = purchases.filter { !it.isAcknowledged }
        acknowledgeAllPurchases(unacknowledged) { acknowledged ->
            if (!acknowledged) {
                coroutineScope.launch(Dispatchers.Main) {
                    onPurchaseFinished(PurchaseStatus.Error, null)
                }
                return@acknowledgeAllPurchases
            }
            coroutineScope.launch(Dispatchers.Main) {
                checkPurchases { status ->
                    onPurchaseFinished(status, null)
                }
            }
        }
    }

    private fun acknowledgeAllPurchases(
        purchases: List<Purchase>,
        onComplete: (Boolean) -> Unit
    ) {
        if (purchases.isEmpty()) {
            onComplete(true)
            return
        }
        var remaining = purchases.size
        var allOk = true
        val lock = Any()
        for (purchase in purchases) {
            val acknowledgePurchaseParams = AcknowledgePurchaseParams.newBuilder()
                .setPurchaseToken(purchase.purchaseToken)
                .build()
            billingClient.acknowledgePurchase(acknowledgePurchaseParams) { billingResult ->
                val done: Boolean
                val success: Boolean
                synchronized(lock) {
                    if (billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
                        allOk = false
                    }
                    remaining--
                    done = remaining == 0
                    success = allOk
                }
                if (done) {
                    onComplete(success)
                }
            }
        }
    }
}
