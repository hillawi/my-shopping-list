package com.ahmedhillawi.myshoppinglist.integration

import com.ahmedhillawi.myshoppinglist.data.SupabaseHouseholdApi
import com.ahmedhillawi.myshoppinglist.data.SupabaseShoppingItemsApi
import com.ahmedhillawi.myshoppinglist.domain.MeasurementUnit
import com.ahmedhillawi.myshoppinglist.domain.ShoppingCategory
import com.ahmedhillawi.myshoppinglist.domain.ShoppingItem
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.realtime.RealtimeChannel
import io.github.jan.supabase.realtime.realtime
import java.io.IOException
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// Exercises SupabaseShoppingItemsApi's real Postgrest calls (update/delete/RLS-scoped select)
// against real Postgres -- these are thin wrappers, but untested against the real schema they'd
// silently break on a column rename or @SerialName mismatch that a fake can't catch. Run manually
// with `supabase start` up locally; skipped automatically otherwise (see LocalSupabase.kt).
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ShoppingItemsApiIntegrationTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        assumeLocalSupabaseRunning()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestUsers()
    }

    // Signs up a fresh member, creates a household for them, and seeds one item -- returning the
    // itemsApi bound to THAT SAME member's client, since RLS scopes every call to the caller's
    // own household membership: an api built from a different/unauthenticated client would see
    // nothing here, not an error, which would make assertions against it pass vacuously.
    private suspend fun newHouseholdWithItem(): Triple<SupabaseShoppingItemsApi, String, Long> {
        val client = newTestClient()
        val userId = client.signUpRandomUser()
        val household = SupabaseHouseholdApi(client).createHousehold("Items API Test Household", userId)
        val householdId = requireNotNull(household.id)
        val itemsApi = SupabaseShoppingItemsApi(client)
        itemsApi.addOrUpdateItem(ShoppingItem(name = "milk", unit = MeasurementUnit.PCS, householdId = householdId))
        val stored = client.from("shopping_items")
            .select { filter { eq("household_id", householdId) } }
            .decodeSingle<ShoppingItem>()
        return Triple(itemsApi, householdId, requireNotNull(stored.id))
    }

    @Test
    fun `updateItem changes name, quantity, unit and category`() = runTest {
        val client = newTestClient()
        val userId = client.signUpRandomUser()
        val household = SupabaseHouseholdApi(client).createHousehold("Update Item Test Household", userId)
        val householdId = requireNotNull(household.id)
        val itemsApi = SupabaseShoppingItemsApi(client)
        itemsApi.addOrUpdateItem(ShoppingItem(name = "milk", unit = MeasurementUnit.PCS, householdId = householdId))
        val id = requireNotNull(
            client.from("shopping_items").select { filter { eq("household_id", householdId) } }
                .decodeSingle<ShoppingItem>().id
        )

        itemsApi.updateItem(id, name = "oat milk", quantity = "2", unit = MeasurementUnit.LITRE, category = ShoppingCategory.DAIRY.name)

        val updated = client.from("shopping_items").select { filter { eq("id", id) } }.decodeSingle<ShoppingItem>()
        assertEquals("oat milk", updated.name)
        assertEquals("2", updated.quantity)
        assertEquals(MeasurementUnit.LITRE, updated.unit)
        assertEquals(ShoppingCategory.DAIRY.name, updated.category)
    }

    @Test
    fun `setPurchased marks an item purchased with a timestamp and can unmark it`() = runTest {
        val (itemsApi, householdId, id) = newHouseholdWithItem()

        // Relative to now, not a fixed date: a free household's RLS hides (and rejects updates
        // producing) purchased items older than 30 days -- see purchase_history_retention.sql.
        val purchasedAt = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS)
        itemsApi.setPurchased(id, isPurchased = true, purchasedAt = purchasedAt.toString())
        val purchased = itemsApi.observeItems(householdId).first().first { it.id == id }
        assertTrue(purchased.isPurchased)
        // Postgres round-trips this as an equivalent offset ("+00:00" rather than "Z") -- compare
        // parsed instants, not the raw string.
        assertEquals(purchasedAt, OffsetDateTime.parse(purchased.purchasedAt))

        itemsApi.setPurchased(id, isPurchased = false, purchasedAt = null)
        val unpurchased = itemsApi.observeItems(householdId).first().first { it.id == id }
        assertTrue(!unpurchased.isPurchased)
        assertNull(unpurchased.purchasedAt)
    }

    @Test
    fun `setImportant toggles the important flag`() = runTest {
        val (itemsApi, householdId, id) = newHouseholdWithItem()

        itemsApi.setImportant(id, isImportant = true)
        assertTrue(itemsApi.observeItems(householdId).first().first { it.id == id }.isImportant)

        itemsApi.setImportant(id, isImportant = false)
        assertTrue(!itemsApi.observeItems(householdId).first().first { it.id == id }.isImportant)
    }

    @Test
    fun `deleteItem removes the row`() = runTest {
        val (itemsApi, householdId, id) = newHouseholdWithItem()

        itemsApi.deleteItem(id)

        val remaining = itemsApi.observeItems(householdId).first()
        assertTrue(remaining.none { it.id == id })
    }

    // Unlike the tests above, which each open a fresh subscription (and so re-read the table), this
    // keeps ONE open across the delete, like the app does. Realtime matches a delete against the
    // household_id filter using only the old row's replica identity, so without `replica identity
    // full` the event is silently dropped and the item lingers on every household member's screen.
    // Runs on a real dispatcher because runTest's virtual time would skip the timeouts.
    @Test
    fun `observeItems pushes a deletion to an already open subscription`() = runBlocking(Dispatchers.Default) {
        val (itemsApi, householdId, id) = newHouseholdWithItem()
        val latest = MutableStateFlow<List<ShoppingItem>>(emptyList())
        val collector = launch { itemsApi.observeItems(householdId).collect { latest.value = it } }

        try {
            // The initial read arrives before the subscription is necessarily live, so keep making
            // edits until one is pushed back -- otherwise a missed delete could just be a late join.
            withTimeout(30_000) {
                var quantity = 1
                do {
                    quantity++
                    itemsApi.updateItem(id, "milk", "$quantity", MeasurementUnit.PCS, ShoppingCategory.GENERAL.name)
                    val pushed = withTimeoutOrNull(1_000) {
                        latest.first { items -> items.any { it.id == id && it.quantity == "$quantity" } }
                    }
                } while (pushed == null)
            }

            itemsApi.deleteItem(id)

            val afterDelete = withTimeoutOrNull(10_000) { latest.first { items -> items.none { it.id == id } } }
            assertNotNull("expected the deletion to be pushed to the open subscription", afterDelete)
        } finally {
            collector.cancelAndJoin()
        }
    }

    // The ViewModel relies on this failure to load the list again: a dropped channel would otherwise
    // go unnoticed, leaving a list that looks fine but never updates.
    @Test
    fun `observeItems fails when its live channel is closed`() = runBlocking(Dispatchers.Default) {
        val client = newTestClient()
        val userId = client.signUpRandomUser()
        val household = SupabaseHouseholdApi(client).createHousehold("Lost Channel Test Household", userId)
        val result = async {
            runCatching { SupabaseShoppingItemsApi(client).observeItems(requireNotNull(household.id)).collect {} }
        }
        val channel = withTimeout(10_000) {
            while (client.realtime.subscriptions.isEmpty()) delay(50)
            client.realtime.subscriptions.values.single().also { channel ->
                channel.status.first { it == RealtimeChannel.Status.SUBSCRIBED }
            }
        }

        channel.unsubscribe()

        val error = withTimeout(10_000) { result.await() }.exceptionOrNull()
        assertTrue("expected an IOException but got $error", error is IOException)
        assertTrue(client.realtime.subscriptions.isEmpty())
    }

    @Test
    fun `observeItems only returns items scoped to the given household`() = runTest {
        val (itemsApiA, householdIdA, _) = newHouseholdWithItem()
        val (_, householdIdB, _) = newHouseholdWithItem()

        // itemsApiA's caller is a member only of household A -- RLS means querying household B's
        // id through their client returns nothing at all, not household B's data, so assert
        // against the meaningful, non-vacuous side: household A's own items.
        val itemsForA = itemsApiA.observeItems(householdIdA).first()
        assertTrue(itemsForA.isNotEmpty())
        assertTrue(itemsForA.all { it.householdId == householdIdA })
        assertTrue(itemsForA.none { it.householdId == householdIdB })
    }
}
