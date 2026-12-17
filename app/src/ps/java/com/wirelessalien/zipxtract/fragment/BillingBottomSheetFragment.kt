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

package com.wirelessalien.zipxtract.fragment

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.android.billingclient.api.ProductDetails
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.data.PurchaseStatus
import com.wirelessalien.zipxtract.databinding.FragmentBillingBottomSheetBinding
import com.wirelessalien.zipxtract.helper.BillingHelper
import com.wirelessalien.zipxtract.helper.primaryOneTimeOffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BillingBottomSheetFragment : BottomSheetDialogFragment() {

    private var _binding: FragmentBillingBottomSheetBinding? = null
    private val binding get() = _binding!!
    private lateinit var billingHelper: BillingHelper
    private var productDetailsList: List<ProductDetails> = emptyList()
    private var selectedProduct: ProductDetails? = null
    private var isPurchasePending = false

    var onPurchaseSuccess: (() -> Unit)? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState) as BottomSheetDialog
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        val cancelable = arguments?.getBoolean(ARG_IS_CANCELABLE, false) ?: false
        dialog.setCanceledOnTouchOutside(cancelable)
        return dialog
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isCancelable = arguments?.getBoolean(ARG_IS_CANCELABLE, false) ?: false
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentBillingBottomSheetBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnPay.isEnabled = false

        binding.tierChipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val index = when (checkedId) {
                R.id.chip_tier_1 -> 0
                R.id.chip_tier_2 -> 1
                R.id.chip_tier_3 -> 2
                else -> -1
            }
            selectedProduct = productDetailsList.getOrNull(index)
            updatePayButton()
        }

        binding.btnPay.setOnClickListener {
            selectedProduct?.let { billingHelper.launchBillingFlow(requireActivity(), it) }
        }

        binding.btnContinueFree.setOnClickListener {
            binding.btnContinueFree.isEnabled = false
            val preferences = PreferenceManager.getDefaultSharedPreferences(requireContext())
            preferences.edit { putBoolean(PREF_USER_IS_FREE_USER, true) }
            parentFragmentManager.setFragmentResult(REQUEST_KEY, Bundle().apply {
                putBoolean(RESULT_KEY, false)
            })
            dismissAllowingStateLoss()
        }

        binding.btnRefresh.setOnClickListener {
            binding.billingProgressBar.visibility = View.VISIBLE
            billingHelper.checkPurchases { status ->
                handleCheckPurchaseResult(status)
            }
        }

        setupBillingHelper()
    }

    private fun setupBillingHelper() {
        billingHelper = BillingHelper(requireContext().applicationContext, viewLifecycleOwner.lifecycleScope) { status, errorMessage ->
            lifecycleScope.launch(Dispatchers.Main) {
                val safeBinding = _binding ?: return@launch
                if (!isAdded) return@launch
                when (status) {
                    is PurchaseStatus.Purchased -> handleValidPurchase()
                    is PurchaseStatus.Pending -> {
                        isPurchasePending = true
                        setTierChipsEnabled(false)
                        safeBinding.description.text = getString(R.string.payment_pending)
                        safeBinding.btnPay.isEnabled = false
                    }
                    is PurchaseStatus.Error -> handleError(errorMessage)
                    is PurchaseStatus.NotPurchased -> {
                        if (errorMessage != null) {
                            if (errorMessage == getString(R.string.purchase_canceled)) {
                                Toast.makeText(
                                    requireContext(),
                                    R.string.purchase_canceled,
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                Toast.makeText(
                                    requireContext(),
                                    getString(R.string.error2, errorMessage),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }
            }
        }

        binding.billingProgressBar.visibility = View.VISIBLE
        billingHelper.startConnection { connected ->
            if (connected) {
                billingHelper.checkPurchases { status ->
                    handleCheckPurchaseResult(status)
                }
            } else {
                handleCheckPurchaseResult(PurchaseStatus.Error)
            }
        }
    }

    private fun handleCheckPurchaseResult(status: PurchaseStatus) {
        lifecycleScope.launch(Dispatchers.Main) {
            val safeBinding = _binding ?: return@launch
            if (!isAdded) return@launch
            safeBinding.billingProgressBar.visibility = View.GONE
            when (status) {
                is PurchaseStatus.Purchased -> handleValidPurchase()
                is PurchaseStatus.Pending -> {
                    isPurchasePending = true
                    setTierChipsEnabled(false)
                    safeBinding.description.text = getString(R.string.payment_pending)
                    safeBinding.btnPay.isEnabled = false
                    billingHelper.queryProducts { products ->
                        lifecycleScope.launch(Dispatchers.Main) {
                            if (_binding == null || !isAdded) return@launch
                            productDetailsList = products
                            updateUIForProducts(products, isPending = true)
                        }
                    }
                }
                is PurchaseStatus.Error -> {
                    isPurchasePending = false
                    handleError(null)
                }
                is PurchaseStatus.NotPurchased -> {
                    isPurchasePending = false
                    billingHelper.queryProducts { products ->
                        lifecycleScope.launch(Dispatchers.Main) {
                            if (_binding == null || !isAdded) return@launch
                            productDetailsList = products
                            updateUIForProducts(products)
                        }
                    }
                }
            }
        }
    }

    private fun setTierChipsEnabled(enabled: Boolean) {
        val safeBinding = _binding ?: return
        listOf(safeBinding.chipTier1, safeBinding.chipTier2, safeBinding.chipTier3).forEach { chip ->
            if (chip.visibility == View.VISIBLE) {
                chip.isEnabled = enabled
            }
        }
    }

    private fun updateUIForProducts(products: List<ProductDetails>, isPending: Boolean = false) {
        isPurchasePending = isPending
        val chips = listOf(binding.chipTier1, binding.chipTier2, binding.chipTier3)
        chips.forEachIndexed { index, chip ->
            val product = products.getOrNull(index)
            if (product != null) {
                val price = product.primaryOneTimeOffer()?.formattedPrice
                chip.text = price ?: chip.text
                chip.isEnabled = !isPending
                chip.visibility = View.VISIBLE
            } else {
                chip.isEnabled = false
                chip.visibility = View.GONE
            }
        }

        if (products.isNotEmpty()) {
            val defaultIndex = if (products.size >= 2) 1 else 0
            chips[defaultIndex].isChecked = true
            selectedProduct = products[defaultIndex]
            updatePayButton()
        } else {
            selectedProduct = null
            binding.btnPay.isEnabled = false
            binding.btnPay.text = getString(R.string.error_loading_data)
        }
    }

    private fun updatePayButton() {
        val price = selectedProduct?.primaryOneTimeOffer()?.formattedPrice
        if (price != null) {
            binding.btnPay.text = getString(R.string.pay_support, price)
            binding.btnPay.isEnabled = !isPurchasePending
        } else {
            binding.btnPay.text = getString(R.string.pay_support_unavailable)
            binding.btnPay.isEnabled = false
        }
    }

    private fun handleValidPurchase() {
        lifecycleScope.launch(Dispatchers.Main) {
            if (_binding == null || !isAdded) return@launch
            val preferences = PreferenceManager.getDefaultSharedPreferences(requireContext())
            preferences.edit { putBoolean(PREF_USER_HAS_ACTIVE_PURCHASE, true) }

            Toast.makeText(
                requireContext(),
                R.string.thank_you_for_your_support,
                Toast.LENGTH_LONG
            ).show()
            onPurchaseSuccess?.invoke()
            parentFragmentManager.setFragmentResult(REQUEST_KEY, Bundle().apply {
                putBoolean(RESULT_KEY, true)
            })
            dismissAllowingStateLoss()
        }
    }

    private fun handleError(errorMessage: String?) {
        val message = errorMessage?.takeIf { it.isNotBlank() } ?: getString(R.string.error_loading_data)
        Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
        binding.btnRefresh.visibility = View.VISIBLE
    }

    companion object {
        const val TAG = "BillingBottomSheetFragment"
        const val REQUEST_KEY = "billing_request_key"
        const val RESULT_KEY = "billing_result_key"
        const val ARG_IS_CANCELABLE = "is_cancelable"
        const val PREF_USER_IS_FREE_USER = "user_is_free_user"
        const val PREF_USER_HAS_ACTIVE_PURCHASE = "user_has_active_purchase"
    }

    override fun onDestroyView() {
        super.onDestroyView()
        if (::billingHelper.isInitialized) {
            billingHelper.endConnection()
        }
        _binding = null
    }
}
