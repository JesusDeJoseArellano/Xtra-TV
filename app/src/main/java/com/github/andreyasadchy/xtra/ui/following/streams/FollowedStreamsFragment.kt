package com.github.andreyasadchy.xtra.ui.following.streams

import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.paging.LoadState
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.RecyclerView
import com.github.andreyasadchy.xtra.R
import com.github.andreyasadchy.xtra.databinding.CommonRecyclerViewLayoutBinding
import com.github.andreyasadchy.xtra.model.ui.Stream
import com.github.andreyasadchy.xtra.ui.common.PagedListFragment
import com.github.andreyasadchy.xtra.ui.common.Scrollable
import com.github.andreyasadchy.xtra.ui.common.StreamsAdapter
import com.github.andreyasadchy.xtra.ui.common.StreamsCompactAdapter
import com.github.andreyasadchy.xtra.ui.following.streams.FollowedStreamsViewModel.Companion.FollowedStreamsViewModelFactory
import com.github.andreyasadchy.xtra.ui.top.TopStreamsFragmentDirections
import com.github.andreyasadchy.xtra.util.C
import com.github.andreyasadchy.xtra.util.prefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class FollowedStreamsFragment : PagedListFragment(), Scrollable {

    private companion object {
        const val AUTO_REFRESH_MS = 60_000L
        const val RETURN_REFRESH_MS = 15_000L
    }

    private var lastRefreshTime = 0L
    private var isLoading = false

    /** The channel that had focus when an automatic refresh started, to put focus back on it. */
    private var refocusChannelId: String? = null
    private var refocusPosition = RecyclerView.NO_POSITION

    private var _binding: CommonRecyclerViewLayoutBinding? = null
    private val binding get() = _binding!!
    private val viewModel: FollowedStreamsViewModel by viewModels { FollowedStreamsViewModelFactory }
    private lateinit var pagingAdapter: PagingDataAdapter<Stream, out RecyclerView.ViewHolder>

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = CommonRecyclerViewLayoutBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        pagingAdapter = if (requireContext().prefs().getString(C.COMPACT_STREAMS, "disabled") != "disabled") {
            StreamsCompactAdapter(this, {
                findNavController().navigate(
                    TopStreamsFragmentDirections.actionGlobalTopFragment(
                        tags = arrayOf(it)
                    )
                )
            })
        } else {
            StreamsAdapter(this, {
                findNavController().navigate(
                    TopStreamsFragmentDirections.actionGlobalTopFragment(
                        tags = arrayOf(it)
                    )
                )
            })
        }
        setAdapter(binding.recyclerView, pagingAdapter)
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, windowInsets ->
            if (activity?.findViewById<LinearLayout>(R.id.navBarContainer)?.isVisible == false) {
                val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
                binding.recyclerView.updatePadding(bottom = insets.bottom)
            }
            WindowInsetsCompat.CONSUMED
        }
    }

    override fun initialize() {
        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.flow.collectLatest { pagingData ->
                    pagingAdapter.submitData(pagingData)
                }
            }
        }
        initializeAdapter(binding, pagingAdapter, enableScrollTopButton = false)
        pagingAdapter.addLoadStateListener {
            val wasLoading = isLoading
            isLoading = it.refresh is LoadState.Loading
            if (wasLoading && it.refresh is LoadState.NotLoading) {
                restoreFocus()
            }
        }
        lastRefreshTime = SystemClock.elapsedRealtime()
        // Keep the Live list up to date without having to refresh it by hand
        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Coming back to the list (from a stream, another screen or another app)
                if (SystemClock.elapsedRealtime() - lastRefreshTime >= RETURN_REFRESH_MS) {
                    autoRefresh(force = true)
                }
                while (isActive) {
                    delay(AUTO_REFRESH_MS)
                    autoRefresh(force = false)
                }
            }
        }
    }

    private fun autoRefresh(force: Boolean) {
        val binding = _binding ?: return
        if (isLoading) return
        // Don't pull the list out from under someone who is scrolled down browsing it with the remote;
        // it refreshes on the next tick once they're back at the top or elsewhere
        if (!force && binding.recyclerView.hasFocus() && binding.recyclerView.canScrollVertically(-1)) return
        lastRefreshTime = SystemClock.elapsedRealtime()
        rememberFocus()
        pagingAdapter.refresh()
    }

    /** Remembers which channel card has focus, if one does. */
    private fun rememberFocus() {
        refocusChannelId = null
        refocusPosition = RecyclerView.NO_POSITION
        val recyclerView = _binding?.recyclerView ?: return
        val card = recyclerView.focusedChild ?: return
        val position = recyclerView.getChildAdapterPosition(card).takeIf { it != RecyclerView.NO_POSITION } ?: return
        refocusPosition = position
        refocusChannelId = pagingAdapter.peek(position)?.channelId
    }

    /**
     * After a refresh, puts focus back on the same channel (wherever it moved to in the list), or on
     * the card in the same place if that channel went offline. Leaves focus alone if it's been moved
     * out of the list meanwhile (e.g. to the tabs).
     */
    private fun restoreFocus() {
        val position = refocusPosition
        val channelId = refocusChannelId
        refocusPosition = RecyclerView.NO_POSITION
        refocusChannelId = null
        if (position == RecyclerView.NO_POSITION) return
        val recyclerView = _binding?.recyclerView ?: return
        val current = activity?.currentFocus
        if (current != null && current !== recyclerView && !current.isDescendantOf(recyclerView)) return
        val items = pagingAdapter.snapshot().items
        if (items.isEmpty()) return
        val index = channelId?.let { id -> items.indexOfFirst { it.channelId == id } }?.takeIf { it >= 0 }
            ?: position.coerceAtMost(items.size - 1)
        recyclerView.post {
            recyclerView.scrollToPosition(index)
            recyclerView.post {
                recyclerView.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus()
            }
        }
    }

    private fun View.isDescendantOf(ancestor: View): Boolean {
        var parent = parent
        while (parent is View) {
            if (parent === ancestor) return true
            parent = parent.parent
        }
        return false
    }

    override fun scrollToTop() {
        binding.recyclerView.scrollToPosition(0)
    }

    override fun onNetworkRestored() {
        pagingAdapter.retry()
    }

    override fun onIntegrityTokenLoaded(callback: String?) {
        when (callback) {
            "refresh" -> {
                lastRefreshTime = SystemClock.elapsedRealtime()
                pagingAdapter.refresh()
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
