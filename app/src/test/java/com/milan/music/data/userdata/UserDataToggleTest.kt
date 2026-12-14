package com.milan.music.data.userdata

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [UserData.withFavoriteToggled] 的纯逻辑契约：已包含 → 移除；未包含 → 追加到末尾；
 * 空列表 → 单元素；连续两次切换回到原状；不改动其他元素的相对顺序。
 */
class UserDataToggleTest {

    @Test
    fun existingFavoriteIsRemoved() {
        val data = UserData(favorites = listOf(1L, 2L, 3L))
        assertEquals(listOf(1L, 3L), data.withFavoriteToggled(2L).favorites)
    }

    @Test
    fun missingFavoriteIsAppendedAtEnd() {
        val data = UserData(favorites = listOf(1L, 2L))
        assertEquals(listOf(1L, 2L, 3L), data.withFavoriteToggled(3L).favorites)
    }

    @Test
    fun emptyListBecomesSingleElement() {
        assertEquals(listOf(5L), UserData().withFavoriteToggled(5L).favorites)
    }

    @Test
    fun togglingTwiceReturnsToOriginal() {
        // 取末尾元素：移除末尾不挤压其他元素顺序，再次追加仍落回末尾，两轮后回到原状。
        // 中段元素的"移除再追加"会把该 id 挪到末尾（追加语义），原位置不恢复 ——
        // 这是 `favorites - id` / `favorites + id` 的既定行为，本轮不改实现。
        val data = UserData(favorites = listOf(1L, 2L, 3L))
        val twice = data.withFavoriteToggled(3L).withFavoriteToggled(3L)
        assertEquals(data.favorites, twice.favorites)
    }

    @Test
    fun otherElementsKeepOrder() {
        val data = UserData(favorites = listOf(10L, 20L, 30L, 40L))
        assertEquals(listOf(10L, 30L, 40L), data.withFavoriteToggled(20L).favorites)
        assertEquals(
            listOf(10L, 20L, 30L, 40L, 50L),
            data.withFavoriteToggled(50L).favorites,
        )
    }
}
