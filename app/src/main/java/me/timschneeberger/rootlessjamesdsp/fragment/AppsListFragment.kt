package me.timschneeberger.rootlessjamesdsp.fragment

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.adapter.AppsListAdapter
import me.timschneeberger.rootlessjamesdsp.databinding.FragmentApplistSheetBinding
import me.timschneeberger.rootlessjamesdsp.model.AppInfo
import me.timschneeberger.rootlessjamesdsp.model.ItemViewModel
import me.timschneeberger.rootlessjamesdsp.utils.extensions.CompatExtensions.getInstalledApplicationsCompat


class AppsListFragment : BottomSheetDialogFragment() {

    private lateinit var binding: FragmentApplistSheetBinding
    private lateinit var adapter: AppsListAdapter
    private lateinit var watcher: TextWatcher

    // Retrieve the shared ViewModel in the parent fragment scope
    private val viewModel: ItemViewModel<AppInfo> by viewModels({ requireParentFragment() })

    override fun onStart() {
        super.onStart()
        val bottomSheetDialog = dialog as? BottomSheetDialog ?: return
        val bottomSheet = bottomSheetDialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?: return
        val targetHeight = (resources.displayMetrics.heightPixels * 0.85f).toInt()
        bottomSheet.layoutParams = bottomSheet.layoutParams.apply {
            height = targetHeight
        }
        BottomSheetBehavior.from(bottomSheet).apply {
            peekHeight = targetHeight
            skipCollapsed = true
            state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = FragmentApplistSheetBinding.inflate(layoutInflater, container, false)

        watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun afterTextChanged(s: Editable?) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                adapter.filter.filter(s)
            }
        }
        binding.filter.addTextChangedListener(watcher)
        binding.filter.text?.clear()

        adapter = AppsListAdapter()
        adapter.existingUids = arguments?.getIntArray(ARG_EXISTING_UIDS)?.toSet().orEmpty()
        adapter.setOnSelectionChangedListener { count ->
            updateSelectionBar(count)
        }

        binding.confirmButton.setOnClickListener {
            val selectedApps = adapter.getSelectedApps()
            if (selectedApps.isNotEmpty()) {
                viewModel.selectItems(selectedApps)
                dismiss()
            }
        }
        updateSelectionBar(0)

        binding.recyclerview.adapter = adapter
        binding.recyclerview.layoutManager = LinearLayoutManagerWrapper(requireContext())

        lifecycleScope.launch {
            binding.loader.isVisible = true
            binding.recyclerview.isVisible = false
            binding.filter.isEnabled = false
            binding.confirmButton.isEnabled = false

            val packageManager = requireContext().packageManager
            val appsData = withContext(Dispatchers.IO) {
                packageManager.getInstalledApplicationsCompat(0)
                    .filterNot { (it.flags and ApplicationInfo.FLAG_INSTALLED) == 0 }
                    .mapIndexed { idx, it ->
                        if (idx % 5 == 0) yield()
                        AppInfo(
                            it.loadLabel(packageManager).toString(),
                            it.packageName,
                            it.loadIcon(packageManager),
                            (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0,
                            it.uid
                        )
                    }
                    .sortedWith(compareBy({ !it.isSystem }, { it.appName.lowercase() }))
            }

            adapter.dataList = appsData
            adapter.filter.filter(binding.filter.text)

            binding.loader.isVisible = false
            binding.recyclerview.isVisible = true
            binding.filter.isEnabled = true
            updateSelectionBar(adapter.getSelectedCount())
        }
        return binding.root
    }

    private fun updateSelectionBar(count: Int) {
        if (!::binding.isInitialized) return
        binding.selectionCount.text = if (count > 0) {
            getString(R.string.app_list_selected_count, count)
        } else {
            getString(R.string.app_list_select_hint)
        }
        binding.confirmButton.text = if (count > 0) {
            getString(R.string.app_list_add_selected, count)
        } else {
            getString(R.string.app_list_add)
        }
        binding.confirmButton.isEnabled = count > 0
    }

    override fun onDestroyView() {
        binding.filter.removeTextChangedListener(watcher)
        super.onDestroyView()
    }

    private class LinearLayoutManagerWrapper(context: Context?) : LinearLayoutManager(context) {
        override fun supportsPredictiveItemAnimations() = false
    }

    companion object {
        private const val ARG_EXISTING_UIDS = "existing_uids"

        fun newInstance(existingUids: IntArray = intArrayOf()): AppsListFragment {
            return AppsListFragment().apply {
                arguments = Bundle().apply {
                    putIntArray(ARG_EXISTING_UIDS, existingUids)
                }
            }
        }
    }
}
