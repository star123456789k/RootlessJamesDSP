package me.timschneeberger.rootlessjamesdsp.fragment

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import com.google.android.material.transition.MaterialSharedAxis
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.OnboardingActivity
import me.timschneeberger.rootlessjamesdsp.databinding.FragmentQuickGuideBinding
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.dpToPx
import me.timschneeberger.rootlessjamesdsp.utils.isRootless

class QuickGuideFragment : Fragment() {
    private var _binding: FragmentQuickGuideBinding? = null
    private val binding get() = _binding!!

    override fun onCreate(savedInstanceState: Bundle?) {
        enterTransition = MaterialSharedAxis(MaterialSharedAxis.X, true)
        returnTransition = MaterialSharedAxis(MaterialSharedAxis.X, false)
        super.onCreate(savedInstanceState)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentQuickGuideBinding.inflate(inflater, container, false)
        val baseBottomPadding = 24.dpToPx
        ViewCompat.setOnApplyWindowInsetsListener(binding.guideScrollview) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(bottom = baseBottomPadding + insets.bottom)
            windowInsets
        }

        if (isRootless()) {
            binding.guideCardSetup.setOnButtonClickListener {
                startActivity(Intent(requireContext(), OnboardingActivity::class.java).apply {
                    putExtra(OnboardingActivity.EXTRA_ROOTLESS_REDO_ADB_SETUP, true)
                })
            }
            binding.guideCardApps.setOnButtonClickListener {
                parentFragmentManager.beginTransaction()
                    .setReorderingAllowed(true)
                    .replace(R.id.settings, LimitationsFragment())
                    .addToBackStack(getString(R.string.troubleshooting_view_limitations))
                    .commit()
            }
        } else {
            binding.guideCardSetup.buttonText = null
            binding.guideCardApps.buttonText = null
        }

        return binding.root
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        fun newInstance() = QuickGuideFragment()
    }
}
