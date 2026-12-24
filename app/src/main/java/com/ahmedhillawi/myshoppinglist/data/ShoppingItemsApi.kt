package com.ahmedhillawi.myshoppinglist.data

import com.ahmedhillawi.myshoppinglist.domain.MeasurementUnit
import com.ahmedhillawi.myshoppinglist.domain.ShoppingItem
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.filter.FilterOperation
import io.github.jan.supabase.postgrest.query.filter.FilterOperator
import io.github.jan.supabase.realtime.RealtimeChannel
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.postgresListDataFlow
import io.github.jan.supabase.realtime.realtime
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Everything ShoppingListViewModel needs from the backend, as a seam: the real implementation
// below wraps the actual Supabase calls, and tests use a hand-written in-memory fake instead of a
// mocking library. The fake deliberately does NOT cover RLS/data-shape behavior -- see the
// integration tests under src/test's `integration` package for that instead.
interface ShoppingItemsApi {
    fun observeItems(householdId: String): Flow<List<ShoppingItem>>
    suspend fun addOrUpdateItem(item: ShoppingItem)
    suspend fun updateItem(id: Long, name: String, quantity: String, unit: MeasurementUnit, category: String)
    suspend fun setPurchased(id: Long, isPurchased: Boolean, purchasedAt: String?)
    suspend fun setImportant(id: Long, isImportant: Boolean)
    suspend fun setArchived(id: Long, isArchived: Boolean, archivedAt: String?)
    suspend fun deleteItem(id: Long)
}

class SupabaseShoppingItemsApi(private val supabase: SupabaseClient) : ShoppingItemsApi {

    // Fails with an IOException when the live connection is lost or rejoined, and the ViewModel then
    // collects again. Supabase's selectAsFlow() would carry on instead, but it never fetches changes
    // missed while disconnected, and can go silent for good if its reconnect overlaps a new
    // subscription (the server then closes the channel).
    override fun observeItems(householdId: String): Flow<List<ShoppingItem>> = channelFlow {
        val channel = supabase.channel("shopping_items:${UUID.randomUUID()}")
        try {
            val items = channel.postgresListDataFlow(
                table = "shopping_items",
                filter = FilterOperation("household_id", FilterOperator.EQ, householdId),
                primaryKey = ShoppingItem::id
            )
            channel.subscribe()
            launch(Dispatchers.Default) {
                channel.status
                    .dropWhile { it == RealtimeChannel.Status.SUBSCRIBING }
                    .first { it != RealtimeChannel.Status.SUBSCRIBED }
                throw IOException("Lost the live connection to shopping_items")
            }
            items.collect { send(it) }
        } finally {
            withContext(NonCancellable) { supabase.realtime.removeChannel(channel) }
        }
    }

    override suspend fun addOrUpdateItem(item: ShoppingItem) {
        // Checks for a household_id+name conflict. If found, updates instead (e.g. setting
        // isPurchased back to false when re-adding an item already in the purchased history).
        supabase.from("shopping_items").upsert(item) {
            onConflict = "household_id,name"
        }
    }

    override suspend fun updateItem(id: Long, name: String, quantity: String, unit: MeasurementUnit, category: String) {
        supabase.from("shopping_items").update({
            ShoppingItem::name setTo name
            ShoppingItem::quantity setTo quantity
            ShoppingItem::unit setTo unit
            ShoppingItem::category setTo category
        }) { filter { ShoppingItem::id eq id } }
    }

    override suspend fun setPurchased(id: Long, isPurchased: Boolean, purchasedAt: String?) {
        supabase.from("shopping_items").update({
            ShoppingItem::isPurchased setTo isPurchased
            ShoppingItem::purchasedAt setTo purchasedAt
        }) { filter { ShoppingItem::id eq id } }
    }

    override suspend fun setImportant(id: Long, isImportant: Boolean) {
        supabase.from("shopping_items").update({
            ShoppingItem::isImportant setTo isImportant
        }) { filter { ShoppingItem::id eq id } }
    }

    override suspend fun setArchived(id: Long, isArchived: Boolean, archivedAt: String?) {
        supabase.from("shopping_items").update({
            ShoppingItem::isArchived setTo isArchived
            ShoppingItem::archivedAt setTo archivedAt
        }) { filter { ShoppingItem::id eq id } }
    }

    override suspend fun deleteItem(id: Long) {
        supabase.from("shopping_items").delete {
            filter { eq("id", id) }
        }
    }
}
