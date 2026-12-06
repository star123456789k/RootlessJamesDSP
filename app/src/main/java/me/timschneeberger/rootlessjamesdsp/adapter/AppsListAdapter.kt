package me.timschneeberger.rootlessjamesdsp.adapter

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Filter
import android.widget.Filterable
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.checkbox.MaterialCheckBox
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.AppInfo

class AppsListAdapter : RecyclerView.Adapter<AppsListAdapter.ViewHolder>(), Filterable {
    var existingUids: Set<Int> = emptySet()

    private val selectedPackages = LinkedHashSet<String>()

    var dataList: List<AppInfo> = emptyList()
        @SuppressLint("NotifyDataSetChanged")
        set(value) {
            field = value
            val availablePackages = value.mapTo(HashSet()) { it.packageName }
            selectedPackages.retainAll(availablePackages)
            filteredDataList = value
            notifyDataSetChanged()
            onSelectionChangedListener?.onSelectionChanged(selectedPackages.size)
        }

    private var filteredDataList: List<AppInfo> = emptyList()

    inner class ViewHolder(private val rootView: ViewGroup) :
        RecyclerView.ViewHolder(rootView), View.OnClickListener {

        init {
            rootView.setOnClickListener(this)
        }

        private val titleView = rootView.findViewById<TextView>(android.R.id.title)
        private val summaryView = rootView.findViewById<TextView>(android.R.id.summary)
        private val iconView = rootView.findViewById<ImageView>(android.R.id.icon)
        private val checkBox = rootView.findViewById<MaterialCheckBox>(R.id.checkbox)

        var data: AppInfo? = null
            set(value) {
                field = value
                value ?: return
                val alreadyAdded = value.uid in existingUids
                val isSelected = alreadyAdded || value.packageName in selectedPackages

                titleView.text = value.appName
                summaryView.text = if (alreadyAdded) {
                    rootView.context.getString(R.string.app_list_already_added, value.packageName)
                } else {
                    value.packageName
                }
                iconView.setImageDrawable(value.icon)
                checkBox.isChecked = isSelected
                checkBox.isEnabled = !alreadyAdded
                rootView.isEnabled = !alreadyAdded
                rootView.alpha = if (alreadyAdded) 0.55f else 1.0f
            }

        override fun onClick(v: View) {
            val item = data ?: return
            if (item.uid in existingUids) return

            if (!selectedPackages.add(item.packageName)) {
                selectedPackages.remove(item.packageName)
            }
            checkBox.isChecked = item.packageName in selectedPackages
            onSelectionChangedListener?.onSelectionChanged(selectedPackages.size)
        }
    }

    fun interface OnSelectionChangedListener {
        fun onSelectionChanged(selectedCount: Int)
    }

    private var onSelectionChangedListener: OnSelectionChangedListener? = null

    fun setOnSelectionChangedListener(listener: OnSelectionChangedListener) {
        this.onSelectionChangedListener = listener
    }

    fun getSelectedApps(): List<AppInfo> {
        return dataList.filter { it.packageName in selectedPackages && it.uid !in existingUids }
    }

    fun getSelectedCount(): Int = selectedPackages.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        ViewHolder(
            LayoutInflater.from(parent.context)
                .inflate(R.layout.item_app_list, parent, false) as ViewGroup
        )

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        if (position >= itemCount)
            return
        holder.data = filteredDataList[position]
    }

    override fun getItemCount(): Int = filteredDataList.size

    override fun getFilter(): Filter {
        return object : Filter() {
            override fun performFiltering(constraint: CharSequence?): FilterResults {
                val query = constraint?.toString()?.trim().orEmpty()
                val snapshot = dataList
                val filtered = if (query.isEmpty()) {
                    snapshot
                } else {
                    snapshot.filter {
                        it.appName.contains(query, ignoreCase = true) ||
                            it.packageName.contains(query, ignoreCase = true)
                    }
                }
                return FilterResults().apply { values = filtered }
            }

            @SuppressLint("NotifyDataSetChanged")
            @Suppress("UNCHECKED_CAST")
            override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
                filteredDataList = (results?.values as? List<AppInfo>) ?: emptyList()
                notifyDataSetChanged()
            }
        }
    }
}
