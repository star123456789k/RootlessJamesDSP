package me.timschneeberger.rootlessjamesdsp.model

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel

class ItemViewModel<T> : ViewModel() {
    private val mutableSelectedItem = MutableLiveData<T>()
    val selectedItem: LiveData<T> get() = mutableSelectedItem

    private val mutableSelectedItems = MutableLiveData<List<T>>(emptyList())
    val selectedItems: LiveData<List<T>> get() = mutableSelectedItems

    fun selectItem(item: T) {
        mutableSelectedItem.value = item!!
    }

    fun selectItems(items: List<T>) {
        mutableSelectedItems.value = items
    }

    fun clearSelectedItems() {
        mutableSelectedItems.value = emptyList()
    }
}