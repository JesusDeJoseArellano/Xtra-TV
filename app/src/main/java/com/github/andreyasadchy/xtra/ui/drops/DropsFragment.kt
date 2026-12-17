package com.github.andreyasadchy.xtra.ui.drops

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.navigation.ui.setupWithNavController
import androidx.recyclerview.widget.RecyclerView
import com.github.andreyasadchy.xtra.R
import com.github.andreyasadchy.xtra.XtraApp
import com.github.andreyasadchy.xtra.databinding.DropsCampaignItemBinding
import com.github.andreyasadchy.xtra.databinding.DropsDropItemBinding
import com.github.andreyasadchy.xtra.databinding.FragmentDropsBinding
import com.github.andreyasadchy.xtra.model.drops.TwitchDrops
import com.github.andreyasadchy.xtra.util.C
import com.github.andreyasadchy.xtra.util.TwitchApiHelper
import com.github.andreyasadchy.xtra.util.prefs
import com.github.andreyasadchy.xtra.util.tokenPrefs
import kotlinx.coroutines.launch

/**
 * Xtra TV: the logged in user's drop campaigns in progress, with each drop's progress and a
 * Claim button for finished ones.
 */
class DropsFragment : Fragment() {

    private var _binding: FragmentDropsBinding? = null
    private val binding get() = _binding!!
    private val adapter = CampaignsAdapter { campaign, drop, button -> claim(campaign, drop, button) }

    private val xtraModule get() = (requireContext().applicationContext as XtraApp).xtraModule
    private fun gqlHeaders() = TwitchApiHelper.getGQLHeaders(requireContext(), true)
    private fun networkLibrary() = requireContext().prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentDropsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        with(binding) {
            toolbar.setupWithNavController(findNavController())
            recyclerView.adapter = adapter
            val padding = resources.getDimensionPixelSize(R.dimen.drops_list_padding)
            ViewCompat.setOnApplyWindowInsetsListener(root) { _, windowInsets ->
                val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                root.updatePadding(top = insets.top, left = insets.left, right = insets.right)
                recyclerView.updatePadding(bottom = padding + insets.bottom)
                windowInsets
            }
        }
        load()
    }

    private fun load() {
        val headers = gqlHeaders()
        if (headers[C.HEADER_TOKEN].isNullOrBlank()) {
            showMessage(getString(R.string.drops_login))
            return
        }
        binding.progressBar.isVisible = true
        binding.message.isVisible = false
        viewLifecycleOwner.lifecycleScope.launch {
            val campaigns = try {
                TwitchDrops.parseInventory(xtraModule.graphQLRepository.loadDropsInventory(networkLibrary(), headers))
            } catch (e: Exception) {
                null
            }
            if (_binding == null) return@launch
            binding.progressBar.isVisible = false
            when {
                campaigns == null -> showMessage(getString(R.string.drops_error))
                campaigns.isEmpty() -> showMessage(getString(R.string.drops_empty))
                else -> {
                    adapter.submit(campaigns)
                    binding.recyclerView.isVisible = true
                }
            }
        }
    }

    private fun showMessage(text: String) {
        binding.recyclerView.isVisible = false
        binding.progressBar.isVisible = false
        binding.message.text = text
        binding.message.isVisible = true
    }

    private fun claim(campaign: TwitchDrops.Campaign, drop: TwitchDrops.Drop, button: View) {
        val claimId = TwitchDrops.claimId(drop, campaign, requireContext().tokenPrefs().getString(C.USER_ID, null)) ?: return
        button.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            val claimed = try {
                TwitchDrops.isClaimSuccessful(xtraModule.graphQLRepository.claimDropRewards(networkLibrary(), gqlHeaders(), claimId))
            } catch (e: Exception) {
                false
            }
            if (_binding == null) return@launch
            if (claimed) {
                Toast.makeText(requireContext(), getString(R.string.drop_claimed, drop.rewards.ifBlank { drop.name }), Toast.LENGTH_LONG).show()
                load()
            } else {
                button.isEnabled = true
                Toast.makeText(requireContext(), R.string.drops_claim_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class CampaignsAdapter(
        private val onClaim: (TwitchDrops.Campaign, TwitchDrops.Drop, View) -> Unit,
    ) : RecyclerView.Adapter<CampaignsAdapter.Holder>() {

        private var campaigns: List<TwitchDrops.Campaign> = emptyList()

        fun submit(list: List<TwitchDrops.Campaign>) {
            campaigns = list
            @Suppress("NotifyDataSetChanged")
            notifyDataSetChanged()
        }

        class Holder(val binding: DropsCampaignItemBinding) : RecyclerView.ViewHolder(binding.root)

        override fun getItemCount() = campaigns.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            return Holder(DropsCampaignItemBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val campaign = campaigns[position]
            with(holder.binding) {
                val context = root.context
                game.text = campaign.game
                this.campaign.text = campaign.name
                notLinked.isVisible = !campaign.linked
                drops.removeAllViews()
                campaign.drops.forEach { drop ->
                    val item = DropsDropItemBinding.inflate(LayoutInflater.from(context), drops, true)
                    item.name.text = drop.name
                    item.rewards.text = drop.rewards
                    item.rewards.isVisible = drop.rewards.isNotBlank() && drop.rewards != drop.name
                    item.progress.progress = if (drop.requiredMinutes > 0) {
                        (drop.currentMinutes * 100 / drop.requiredMinutes).coerceIn(0, 100)
                    } else 0
                    item.minutes.text = context.getString(R.string.drops_minutes, drop.currentMinutes.coerceAtMost(drop.requiredMinutes), drop.requiredMinutes)
                    when {
                        drop.claimed -> {
                            item.claim.isVisible = true
                            item.claim.isEnabled = false
                            item.claim.text = context.getString(R.string.drops_claimed)
                        }
                        drop.claimable -> {
                            item.claim.isVisible = true
                            item.claim.isEnabled = true
                            item.claim.text = context.getString(R.string.drops_claim)
                            item.claim.setOnClickListener { onClaim(campaign, drop, it) }
                        }
                        else -> item.claim.isVisible = false
                    }
                }
            }
        }
    }
}
