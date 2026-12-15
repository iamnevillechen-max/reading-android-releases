package io.legado.app.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import io.legado.app.constant.AppPattern
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.utils.cnCompare
import io.legado.app.utils.splitNotBlank
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

@Dao
interface BookSourceDao {

    @Query("select * from book_sources_part order by customOrder asc")
    fun flowAll(): Flow<List<BookSourcePart>>

    @Query(
        """select bp.*
        from book_sources b join book_sources_part bp on b.bookSourceUrl = bp.bookSourceUrl 
        where b.bookSourceName like '%' || :searchKey || '%'
        or b.bookSourceGroup like '%' || :searchKey || '%'
        or b.bookSourceUrl like '%' || :searchKey || '%'
        or b.bookSourceComment like '%' || :searchKey || '%' 
        order by b.customOrder asc"""
    )
    fun flowSearch(searchKey: String): Flow<List<BookSourcePart>>

    @Query(
        """select * from book_sources 
        where bookSourceName like '%' || :searchKey || '%'
        or bookSourceGroup like '%' || :searchKey || '%'
        or bookSourceUrl like '%' || :searchKey || '%'
        or bookSourceComment like '%' || :searchKey || '%' 
        order by customOrder asc"""
    )
    fun search(searchKey: String): List<BookSource>

    @Query(
        """select bp.*
        from book_sources b join book_sources_part bp on b.bookSourceUrl = bp.bookSourceUrl 
        where b.enabled = 1 
        and (b.bookSourceName like '%' || :searchKey || '%' 
        or b.bookSourceGroup like '%' || :searchKey || '%' 
        or b.bookSourceUrl like '%' || :searchKey || '%'  
        or b.bookSourceComment like '%' || :searchKey || '%')
        order by b.customOrder asc"""
    )
    fun flowSearchEnabled(searchKey: String): Flow<List<BookSourcePart>>

    @Query(
        """select * from book_sources_part 
        where bookSourceGroup = :searchKey
        or bookSourceGroup like :searchKey || ',%' 
        or bookSourceGroup like  '%,' || :searchKey
        or bookSourceGroup like  '%,' || :searchKey || ',%' 
        order by customOrder asc"""
    )
    fun flowGroupSearch(searchKey: String): Flow<List<BookSourcePart>>

    @Query(
        """select * from book_sources 
        where bookSourceGroup = :searchKey
        or bookSourceGroup like :searchKey || ',%' 
        or bookSourceGroup like  '%,' || :searchKey
        or bookSourceGroup like  '%,' || :searchKey || ',%' 
        order by customOrder asc"""
    )
    fun groupSearch(searchKey: String): List<BookSource>

    @Query("select * from book_sources_part where enabled = 1 order by customOrder asc")
    fun flowEnabled(): Flow<List<BookSourcePart>>

    @Query("select * from book_sources_part where enabled = 0 order by customOrder asc")
    fun flowDisabled(): Flow<List<BookSourcePart>>

    @Query(
        """select * from book_sources_part 
        where enabledExplore = 1 and hasExploreUrl = 1 order by customOrder asc"""
    )
    fun flowExplore(): Flow<List<BookSourcePart>>

    @Query("select * from book_sources_part where hasLoginUrl = 1 order by customOrder asc")
    fun flowLogin(): Flow<List<BookSourcePart>>

    @Query(
        """select * from book_sources_part 
        where bookSourceGroup is null or bookSourceGroup = '' or bookSourceGroup like '%未分组%'
        order by customOrder asc"""
    )
    fun flowNoGroup(): Flow<List<BookSourcePart>>

    @Query("select * from book_sources_part where enabledExplore = 1 order by customOrder asc")
    fun flowEnabledExplore(): Flow<List<BookSourcePart>>

    @Query("select * from book_sources_part where enabledExplore = 0 order by customOrder asc")
    fun flowDisabledExplore(): Flow<List<BookSourcePart>>

    @Query(
        """select * from book_sources_part 
        where enabledExplore = 1 
        and hasExploreUrl = 1 
        and (bookSourceGroup like '%' || :key || '%' 
            or bookSourceName like '%' || :key || '%') 
        order by customOrder asc"""
    )
    fun flowExplore(key: String): Flow<List<BookSourcePart>>

    @Query(
        """select * from book_sources_part 
        where enabledExplore = 1 
        and hasExploreUrl = 1 
        and (bookSourceGroup = :key
            or bookSourceGroup like :key || ',%' 
            or bookSourceGroup like  '%,' || :key
            or bookSourceGroup like  '%,' || :key || ',%') 
        order by customOrder asc"""
    )
    fun flowGroupExplore(key: String): Flow<List<BookSourcePart>>

    @Query("select distinct bookSourceGroup from book_sources where trim(bookSourceGroup) <> ''")
    fun flowGroupsUnProcessed(): Flow<List<String>>

    @Query(
        """select distinct bookSourceGroup from book_sources 
        where enabled = 1 and trim(bookSourceGroup) <> ''"""
    )
    fun flowEnabledGroupsUnProcessed(): Flow<List<String>>

    @Query(
        """select distinct bookSourceGroup from book_sources 
        where enabledExplore = 1 
        and trim(exploreUrl) <> '' 
        and trim(bookSourceGroup) <> ''
        order by customOrder"""
    )
    fun flowExploreGroupsUnProcessed(): Flow<List<String>>

    @Query(
        """select * from book_sources 
        where bookSourceGroup like '%' || :group || '%' order by customOrder asc"""
    )
    fun getByGroup(group: String): List<BookSource>

    @Query(
        """select * from book_sources 
        where enabled = 1 
        and (bookSourceGroup = :group
            or bookSourceGroup like :group || ',%' 
            or bookSourceGroup like  '%,' || :group
            or bookSourceGroup like  '%,' || :group || ',%')
        order by customOrder asc"""
    )
    fun getEnabledByGroup(group: String): List<BookSource>

    @Query(
        """select * from book_sources_part 
        where enabled = 1 
        and (bookSourceGroup = :group
            or bookSourceGroup like :group || ',%' 
            or bookSourceGroup like  '%,' || :group
            or bookSourceGroup like  '%,' || :group || ',%')
        order by customOrder asc"""
    )
    fun getEnabledPartByGroup(group: String): List<BookSourcePart>

    @Query(
        """select * from book_sources 
        where bookUrlPattern != 'NONE' and bookSourceType = :type order by customOrder asc"""
    )
    fun getEnabledByType(type: Int): List<BookSource>

    @Query("select * from book_sources where enabled = 1 and bookSourceUrl = :baseUrl")
    fun getBookSourceAddBook(baseUrl: String): BookSource?

    @get:Query(
        """select bp.* 
        from book_sources b join book_sources_part bp on b.bookSourceUrl = bp.bookSourceUrl
        where b.enabled = 1 
        and trim(b.bookUrlPattern) <> '' 
        and trim(b.bookUrlPattern) <> 'NONE' 
        order by b.customOrder"""
    )
    val hasBookUrlPattern: List<BookSourcePart>

    @get:Query("select * from book_sources where bookSourceGroup is null or bookSourceGroup = ''")
    val noGroup: List<BookSource>

    @get:Query("select * from book_sources order by customOrder asc")
    val all: List<BookSource>

    @get:Query("select * from book_sources_part order by customOrder asc")
    val allPart: List<BookSourcePart>

    @get:Query("select * from book_sources where enabled = 1 order by customOrder")
    val allEnabled: List<BookSource>

    @get:Query("select * from book_sources_part where enabled = 1 order by customOrder asc")
    val allEnabledPart: List<BookSourcePart>

    // Literal categories can be decoded immediately; don't let thousands of slow dynamic
    // category scripts occupy every first-round worker ahead of ordinary configured routes.
    @get:Query("""select bp.* from book_sources b join book_sources_part bp
        on b.bookSourceUrl = bp.bookSourceUrl where b.enabled = 1 and b.enabledExplore = 1
        and b.exploreUrl is not null and trim(b.exploreUrl) <> ''
        and coalesce(b.searchUrl, '') <> 'reader-cloud://source'
        order by case when lower(substr(ltrim(b.exploreUrl), 1, 4)) in ('<js>', '@js:') then 1 else 0 end,
        b.customOrder asc, b.bookSourceUrl asc""")
    val aggregateExploreParts: List<BookSourcePart>

    /** Fetch only the menu being parsed. A catalogue can contain tens of MB of scripts. */
    @Query("select exploreUrl from book_sources where bookSourceUrl = :id and enabled = 1 and enabledExplore = 1")
    fun exploreMenu(id: String): String?

    @Query("select bookSourceUrl from book_sources order by customOrder asc")
    fun backupSourceIds(): List<String>

    @Query("select * from book_sources where bookSourceUrl in (:urls)")
    fun backupSources(urls: List<String>): List<BookSource>

    @get:Query("select * from book_sources where enabled = 0 order by customOrder")
    val allDisabled: List<BookSource>

    @get:Query(
        """select * from book_sources 
        where bookSourceGroup is null or bookSourceGroup = '' or bookSourceGroup like '%未分组%'"""
    )
    val allNoGroup: List<BookSource>

    @get:Query("select * from book_sources where enabledExplore = 1 order by customOrder")
    val allEnabledExplore: List<BookSource>

    @get:Query("select * from book_sources where enabledExplore = 0 order by customOrder")
    val allDisabledExplore: List<BookSource>

    @get:Query("select * from book_sources where loginUrl is not null and loginUrl != ''")
    val allLogin: List<BookSource>

    @get:Query(
        """select bp.*
        from book_sources b join book_sources_part bp on b.bookSourceUrl = bp.bookSourceUrl 
        where b.enabled = 1 and b.bookSourceType = 0 order by b.customOrder"""
    )
    val allTextEnabledPart: List<BookSourcePart>

    @get:Query(
        """select distinct bookSourceGroup from book_sources 
        where trim(bookSourceGroup) <> ''"""
    )
    val allGroupsUnProcessed: List<String>

    @get:Query(
        """select distinct bookSourceGroup from book_sources 
        where enabled = 1 and trim(bookSourceGroup) <> ''"""
    )
    val allEnabledGroupsUnProcessed: List<String>

    @Query("select * from book_sources where bookSourceUrl = :key")
    fun getBookSource(key: String): BookSource?

    @Query("select * from book_sources_part where bookSourceUrl = :key")
    fun getBookSourcePart(key: String): BookSourcePart?

    @Query("select count(*) from book_sources")
    fun allCount(): Int

    @Query("SELECT EXISTS(select 1 from book_sources where bookSourceUrl = :key)")
    fun has(key: String): Boolean

    // A monotonically advancing window avoids full rule lists and OFFSET drift when
    // rules become disabled. A rowid is only a hint, never proof of rule identity.
    @Query("select rowid from book_sources where rowid > :after order by rowid limit :limit")
    fun auditIds(after: Long, limit: Int): List<Long>

    @Query("""select b.* from book_sources b where b.rowid = :id and b.enabled = 1
        and b.bookSourceType = 0 and coalesce(b.searchUrl,'') <> 'reader-cloud://source'
        and coalesce(trim(b.loginUrl),'') = '' and coalesce(trim(b.loginUi),'') = ''
        and coalesce(trim(b.loginCheckJs),'') = '' and coalesce(trim(b.header),'') in ('','{}','null')
        and coalesce(trim(b.jsLib),'') = ''
        and not exists (select 1 from books where origin = b.bookSourceUrl)
        and not exists (select 1 from searchBooks where origin = b.bookSourceUrl)
        and not exists (select 1 from caches where `key` in ('loginHeader_' || b.bookSourceUrl, 'userInfo_' || b.bookSourceUrl))""")
    fun auditCandidate(id: Long): BookSource?

    // Only lightweight fields leave SQLite. Never materialize rule text to clean a library.
    @Query("""select bookSourceUrl, bookSourceGroup, enabled, enabledExplore,
        substr(bookSourceComment,1,256) as evidence,
        (coalesce(trim(searchUrl),'') = '' and coalesce(trim(exploreUrl),'') = ''
         and coalesce(trim(bookUrlPattern),'') = '' and coalesce(trim(jsLib),'') = ''
         and coalesce(ruleBookInfo,'') in ('','{}','null') and coalesce(ruleToc,'') in ('','{}','null')
         and coalesce(ruleContent,'') in ('','{}','null') and coalesce(ruleSearch,'') in ('','{}','null')
         and coalesce(ruleExplore,'') in ('','{}','null')) as emptyRule
        from book_sources where bookSourceUrl > :after and enabled = 1 and bookSourceType = 0
        and (bookSourceGroup like '%失效%' or
             (coalesce(trim(searchUrl),'') = '' and coalesce(trim(exploreUrl),'') = ''))
        and coalesce(searchUrl,'') <> 'reader-cloud://source'
        and coalesce(trim(loginUrl),'') = '' and coalesce(trim(loginUi),'') = ''
        and coalesce(trim(loginCheckJs),'') = '' and coalesce(trim(header),'') in ('','{}','null')
        and bookSourceUrl not in (select origin from books union select origin from searchBooks)
        and not exists (select 1 from caches where `key` in ('loginHeader_' || book_sources.bookSourceUrl, 'userInfo_' || book_sources.bookSourceUrl))
        order by bookSourceUrl limit :limit""")
    fun cleanupPage(after: String, limit: Int): List<CleanupRow>

    @Query("""select bookSourceUrl, bookSourceGroup, enabled, enabledExplore, null as evidence, 0 as emptyRule
        from book_sources where bookSourceUrl > :after and bookSourceGroup like '%' || :marker || '%'
        order by bookSourceUrl limit :limit""")
    fun cleanedPage(after: String, marker: String, limit: Int): List<CleanupRow>

    @Query("""update book_sources set bookSourceGroup = :groups, enabled = :active,
        enabledExplore = :explore where bookSourceUrl = :id""")
    fun setCleanupState(id: String, groups: String?, active: Boolean, explore: Boolean)

    data class CleanupRow(val bookSourceUrl: String, val bookSourceGroup: String?, val enabled: Boolean,
        val enabledExplore: Boolean, val evidence: String?, val emptyRule: Boolean)

    /** Keyset pages keep migration independent of rule count and rule body size. */
    @Query("select * from book_sources where (:after is null or bookSourceUrl > :after) order by bookSourceUrl limit :limit")
    fun cloudMigrationPage(after: String?, limit: Int): List<BookSource>

    @Query("select distinct origin from books union select distinct origin from searchBooks")
    fun cloudProtectedOrigins(): List<String>

    @Query("select bookSourceUrl from book_sources where enabled = 1 and searchUrl = :marker and bookSourceComment like '雲端規則 SHA-256 %'")
    fun cloudActiveSourceIds(marker: String): List<String>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertCloudNew(vararg source: BookSource): List<Long>

    /** UPDATE preserves source identity and dependent searchBooks (DELETE/REPLACE would cascade). */
    @Update
    fun updateCloudSource(source: BookSource): Int

    @Query("select bookSourceUrl from book_sources where searchUrl = :marker")
    fun placeholderSourceIds(marker: String): List<String>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertNewLocalSource(source: BookSource)

    /** Preserve same-ID references; REPLACE would cascade-delete dependent search results. */
    @Transaction
    fun insert(vararg bookSource: BookSource) {
        bookSource.forEach { source ->
            if (updateCloudSource(source) == 0) insertNewLocalSource(source)
        }
    }

    @Update
    fun update(vararg bookSource: BookSource)

    @Delete
    fun delete(vararg bookSource: BookSource)

    @Query("delete from book_sources where bookSourceUrl = :key")
    fun delete(key: String)

    @Transaction
    fun delete(bookSources: List<BookSourcePart>) {
        for (bs in bookSources) {
            delete(bs.bookSourceUrl)
        }
    }

    @get:Query("select min(customOrder) from book_sources")
    val minOrder: Int

    @get:Query("select max(customOrder) from book_sources")
    val maxOrder: Int

    @get:Query(
        """select exists (select 1 
        from book_sources group by customOrder having count(customOrder) > 1)"""
    )
    val hasDuplicateOrder: Boolean

    @Query("update book_sources set enabled = :enable where bookSourceUrl = :bookSourceUrl")
    fun enable(bookSourceUrl: String, enable: Boolean)

    @Transaction
    fun enable(enable: Boolean, bookSources: List<BookSourcePart>) {
        for (bs in bookSources) {
            enable(bs.bookSourceUrl, enable)
        }
    }

    @Query("update book_sources set enabledExplore = :enable where bookSourceUrl = :bookSourceUrl")
    fun enableExplore(bookSourceUrl: String, enable: Boolean)

    @Transaction
    fun enableExplore(enable: Boolean, bookSources: List<BookSourcePart>) {
        for (bs in bookSources) {
            enableExplore(bs.bookSourceUrl, enable)
        }
    }

    @Query(
        """update book_sources 
        set customOrder = :customOrder where bookSourceUrl = :bookSourceUrl"""
    )
    fun upOrder(bookSourceUrl: String, customOrder: Int)

    @Transaction
    fun upOrder(bookSources: List<BookSourcePart>) {
        for (bs in bookSources) {
            upOrder(bs.bookSourceUrl, bs.customOrder)
        }
    }

    fun upOrder(bookSource: BookSourcePart) {
        upOrder(bookSource.bookSourceUrl, bookSource.customOrder)
    }

    @Query(
        """update book_sources 
        set bookSourceGroup = :bookSourceGroup where bookSourceUrl = :bookSourceUrl"""
    )
    fun upGroup(bookSourceUrl: String, bookSourceGroup: String)

    @Transaction
    fun upGroup(bookSources: List<BookSourcePart>) {
        for (bs in bookSources) {
            bs.bookSourceGroup?.let { upGroup(bs.bookSourceUrl, it) }
        }
    }

    private fun dealGroups(list: List<String>): List<String> {
        val groups = linkedSetOf<String>()
        list.forEach {
            it.splitNotBlank(AppPattern.splitGroupRegex).forEach { group ->
                groups.add(group)
            }
        }
        return groups.sortedWith { o1, o2 ->
            o1.cnCompare(o2)
        }
    }

    fun allGroups(): List<String> = dealGroups(allGroupsUnProcessed)

    fun allEnabledGroups(): List<String> = dealGroups(allEnabledGroupsUnProcessed)

    fun flowGroups(): Flow<List<String>> {
        return flowGroupsUnProcessed().map { list ->
            dealGroups(list)
        }.flowOn(IO)
    }

    fun flowExploreGroups(): Flow<List<String>> {
        return flowExploreGroupsUnProcessed().map { list ->
            dealGroups(list)
        }.flowOn(IO)
    }

    fun flowEnabledGroups(): Flow<List<String>> {
        return flowEnabledGroupsUnProcessed().map { list ->
            dealGroups(list)
        }.flowOn(IO)
    }
}
