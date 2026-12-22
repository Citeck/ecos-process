package ru.citeck.ecos.process.domain.proctask

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import ru.citeck.ecos.commons.data.DataValue
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.process.domain.proctask.dto.ProcTaskDto
import ru.citeck.ecos.process.domain.proctask.service.ATT_CURRENT_USER
import ru.citeck.ecos.process.domain.proctask.service.ATT_CURRENT_USER_WITH_AUTH
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskAccessService
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskSqlQueryBuilder.Companion.ATT_ACTOR
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskSqlQueryBuilder.Companion.ATT_ASSIGNEE
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskSqlQueryBuilder.Companion.ATT_DOCUMENT
import ru.citeck.ecos.process.domain.proctask.service.TaskActorsUtils
import ru.citeck.ecos.records2.predicate.PredicateUtils
import ru.citeck.ecos.records2.predicate.model.Predicates
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.atts.dto.RecordAtts
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.records3.record.dao.query.dto.res.RecsQueryRes
import ru.citeck.ecos.webapp.api.authority.EcosAuthoritiesApi
import ru.citeck.ecos.webapp.api.entity.EntityRef
import java.time.Instant

class ProcTaskAccessServiceTest {

    private val authoritiesApi: EcosAuthoritiesApi = mock()
    private val recordsService: RecordsService = mock()
    private val taskActorsUtils: TaskActorsUtils = mock()

    private val service = ProcTaskAccessService(
        authoritiesApi = authoritiesApi,
        recordsService = recordsService,
        taskActorsUtils = taskActorsUtils
    )

    @Test
    fun `blank current user is denied on search and read`() {
        val task = ProcTaskDto(id = "t1", created = Instant.EPOCH)
        AuthContext.runAsFull("", emptyList()) {
            assertThat(PredicateUtils.isAlwaysFalse(service.applySearchAccessFilter(Predicates.alwaysTrue()))).isTrue()
            assertThat(service.filterReadableTasks(listOf(task))).isEmpty()
            assertThat(service.hasDocumentReadPermission(listOf(EntityRef.valueOf("emodel/doc@1"))))
                .containsEntry(EntityRef.valueOf("emodel/doc@1"), false)
        }
    }

    @Test
    fun `top-level actor and actorManager and assignee self predicates skip subordinates rpc`() {
        whenever(authoritiesApi.getPersonRef("alice")).thenReturn(EntityRef.valueOf("emodel/person@alice"))

        AuthContext.runAsFull("alice", emptyList()) {
            val actorPred = Predicates.and(
                Predicates.eq(ATT_ACTOR, ATT_CURRENT_USER_WITH_AUTH),
                Predicates.eq("name", "Review")
            )
            assertThat(service.applySearchAccessFilter(actorPred)).isSameAs(actorPred)

            val managerPred = Predicates.eq(ProcTaskAccessService.ATT_ACTOR_MANAGER, ATT_CURRENT_USER_WITH_AUTH)
            assertThat(service.applySearchAccessFilter(managerPred)).isSameAs(managerPred)

            val assigneePred = Predicates.eq(ATT_ASSIGNEE, ATT_CURRENT_USER)
            assertThat(service.applySearchAccessFilter(assigneePred)).isSameAs(assigneePred)
        }

        verify(recordsService, never()).query(any<RecordsQuery>())
    }

    @Test
    fun `batch document permission check isolates sources and falls back per-doc within small failing batch`() {
        val goodDoc = EntityRef.valueOf("emodel/doc@good")
        val brokenSameSourceDoc = EntityRef.valueOf("emodel/doc@broken")
        val downAppDoc = EntityRef.valueOf("broken/doc@1")

        whenever(recordsService.getAtts(eq(listOf(goodDoc, brokenSameSourceDoc)), any<Map<String, *>>()))
            .thenThrow(RuntimeException("partial batch error"))
        whenever(recordsService.getAtts(eq(listOf(downAppDoc)), any<Map<String, *>>()))
            .thenThrow(RuntimeException("remote app down"))
        whenever(recordsService.getAtt(eq(goodDoc), any())).thenReturn(DataValue.TRUE)
        whenever(recordsService.getAtt(eq(brokenSameSourceDoc), any())).thenThrow(RuntimeException("broken"))

        val perms = AuthContext.runAsFull("alice", emptyList()) {
            service.hasDocumentReadPermission(listOf(goodDoc, brokenSameSourceDoc, downAppDoc))
        }

        assertThat(perms)
            .containsEntry(goodDoc, true)
            .containsEntry(brokenSameSourceDoc, false)
            .containsEntry(downAppDoc, false)
    }

    @Test
    fun `document IN with invalid blank element does not skip access filter`() {
        whenever(authoritiesApi.getPersonRef("alice")).thenReturn(EntityRef.valueOf("emodel/person@alice"))
        whenever(recordsService.query(any<RecordsQuery>())).thenReturn(RecsQueryRes())

        val pred = Predicates.inVals(ATT_DOCUMENT, listOf("emodel/doc@1", ""))
        val filtered = AuthContext.runAsFull("alice", emptyList()) {
            service.applySearchAccessFilter(pred)
        }

        assertThat(filtered).isNotSameAs(pred)
        verify(recordsService, never()).getAtts(any<Collection<EntityRef>>(), any<Map<String, *>>())
    }

    @Test
    fun `admin and system bypass search and read filters without extra rpc calls`() {
        val task = ProcTaskDto(id = "t1", created = Instant.EPOCH)
        val pred = Predicates.eq("name", "Secret")

        for (role in listOf(AuthRole.ADMIN, AuthRole.SYSTEM)) {
            AuthContext.runAsFull("poweruser", listOf(role)) {
                assertThat(service.applySearchAccessFilter(pred)).isSameAs(pred)
                assertThat(service.filterReadableTasks(listOf(task))).containsExactly(task)
            }
        }

        verify(recordsService, never()).query(any<RecordsQuery>())
        verify(recordsService, never()).getAtts(any<Collection<EntityRef>>(), any<Map<String, *>>())
    }

    @Test
    fun `failed subordinates query fails closed without throwing`() {
        whenever(authoritiesApi.getPersonRef("alice")).thenReturn(EntityRef.valueOf("emodel/person@alice"))
        whenever(recordsService.query(any<RecordsQuery>())).thenThrow(RuntimeException("emodel unavailable"))

        val subordinates = AuthContext.runAsFull("alice", emptyList()) {
            service.getAllSubordinates(ATT_CURRENT_USER_WITH_AUTH)
        }

        assertThat(subordinates).isEmpty()
    }

    @Test
    fun `readable single document fast path skips subordinates query`() {
        val doc = EntityRef.valueOf("emodel/doc@1")
        whenever(authoritiesApi.getPersonRef("alice")).thenReturn(EntityRef.valueOf("emodel/person@alice"))
        whenever(recordsService.getAtts(eq(listOf(doc)), any<Map<String, *>>())).thenReturn(
            listOf(RecordAtts(doc).apply { setAtt("permissions._has.Read?bool!", true) })
        )

        val pred = Predicates.eq(ATT_DOCUMENT, doc.toString())
        val filtered = AuthContext.runAsFull("alice", emptyList()) {
            service.applySearchAccessFilter(pred)
        }

        assertThat(filtered).isSameAs(pred)
        verify(recordsService, never()).query(any<RecordsQuery>())
    }

    @Test
    fun `batch document permission check matches by record id and never misaligns when entries are dropped or reordered`() {
        val forbiddenDoc = EntityRef.valueOf("emodel/doc@forbidden")
        val readableDoc = EntityRef.valueOf("emodel/doc@readable")

        // Downstream returns only readableDoc (dropping forbiddenDoc at index 0)
        whenever(recordsService.getAtts(eq(listOf(forbiddenDoc, readableDoc)), any<Map<String, *>>())).thenReturn(
            listOf(RecordAtts(readableDoc).apply { setAtt("permissions._has.Read?bool!", true) })
        )

        val perms = AuthContext.runAsFull("alice", emptyList()) {
            service.hasDocumentReadPermission(listOf(forbiddenDoc, readableDoc))
        }

        assertThat(perms).containsEntry(forbiddenDoc, false).containsEntry(readableDoc, true)
    }

    @Test
    fun `document IN exceeding fast path cap skips document permission rpc and uses actor access predicate`() {
        whenever(authoritiesApi.getPersonRef("alice")).thenReturn(EntityRef.valueOf("emodel/person@alice"))
        whenever(recordsService.query(any<RecordsQuery>())).thenReturn(RecsQueryRes())

        val manyDocs = (1..150).map { "emodel/doc@$it" }
        val pred = Predicates.inVals(ATT_DOCUMENT, manyDocs)
        val filtered = AuthContext.runAsFull("alice", emptyList()) {
            service.applySearchAccessFilter(pred)
        }

        assertThat(filtered).isNotSameAs(pred)
        verify(recordsService, never()).getAtts(any<Collection<EntityRef>>(), any<Map<String, *>>())
    }

    @Test
    fun `placeholder literals in document predicate do not trigger document permission fast path`() {
        whenever(authoritiesApi.getPersonRef("alice")).thenReturn(EntityRef.valueOf("emodel/person@alice"))
        whenever(recordsService.query(any<RecordsQuery>())).thenReturn(RecsQueryRes())

        for (placeholder in listOf(ATT_CURRENT_USER_WITH_AUTH, ATT_CURRENT_USER)) {
            val pred = Predicates.eq(ATT_DOCUMENT, placeholder)
            val filtered = AuthContext.runAsFull("alice", emptyList()) {
                service.applySearchAccessFilter(pred)
            }
            assertThat(filtered).isNotSameAs(pred)
        }
        verify(recordsService, never()).getAtts(any<Collection<EntityRef>>(), any<Map<String, *>>())
    }

    @Test
    fun `subordinates pagination loads multiple pages even when hasMore is false`() {
        whenever(authoritiesApi.getPersonRef(any())).thenAnswer { inv ->
            EntityRef.valueOf("emodel/person@${inv.getArgument<String>(0)}")
        }

        val page1 = (1..300).map { EntityRef.valueOf("emodel/person@sub$it") }
        val page2 = (301..350).map { EntityRef.valueOf("emodel/person@sub$it") }
        var callCount = 0
        whenever(recordsService.query(any<RecordsQuery>())).thenAnswer { inv ->
            callCount++
            val query = inv.getArgument<RecordsQuery>(0)
            val isBossQuery = query.query.toString().contains("emodel/person@boss")
            if (isBossQuery && query.page.skipCount == 0) {
                RecsQueryRes<EntityRef>().apply {
                    setRecords(page1)
                    // hasMore intentionally left false (default) to verify pagination does not prematurely stop
                }
            } else if (isBossQuery && query.page.skipCount == 300) {
                RecsQueryRes<EntityRef>().apply {
                    setRecords(page2)
                }
            } else {
                RecsQueryRes<EntityRef>()
            }
        }

        val subs = AuthContext.runAsFull("boss", emptyList()) {
            service.getAllSubordinates(ATT_CURRENT_USER_WITH_AUTH)
        }

        assertThat(subs).hasSize(350)
        assertThat(subs).contains("sub1", "sub300", "sub350")
        assertThat(callCount).isGreaterThanOrEqualTo(3)
    }

    @Test
    fun `subordinates pagination aborts cleanly without traversing next frontier on mid-pagination failure`() {
        whenever(authoritiesApi.getPersonRef(any())).thenAnswer { inv ->
            EntityRef.valueOf("emodel/person@${inv.getArgument<String>(0)}")
        }

        val page1 = (1..300).map { EntityRef.valueOf("emodel/person@sub$it") }
        var callCount = 0
        whenever(recordsService.query(any<RecordsQuery>())).thenAnswer { inv ->
            callCount++
            val query = inv.getArgument<RecordsQuery>(0)
            if (query.page.skipCount == 0) {
                RecsQueryRes<EntityRef>().apply {
                    setRecords(page1)
                }
            } else {
                throw RuntimeException("emodel timeout on page 2")
            }
        }

        val subs = AuthContext.runAsFull("boss", emptyList()) {
            service.getAllSubordinates(ATT_CURRENT_USER_WITH_AUTH)
        }

        assertThat(subs).hasSize(300)
        assertThat(subs).contains("sub1", "sub300")
        assertThat(callCount).isEqualTo(2)
    }

    @Test
    fun `not predicate wrapping readable document never triggers document fast path`() {
        whenever(authoritiesApi.getPersonRef("alice")).thenReturn(EntityRef.valueOf("emodel/person@alice"))
        whenever(recordsService.query(any<RecordsQuery>())).thenReturn(RecsQueryRes())

        val pred = Predicates.not(Predicates.eq(ATT_DOCUMENT, "emodel/doc@public"))
        val filtered = AuthContext.runAsFull("alice", emptyList()) {
            service.applySearchAccessFilter(pred)
        }

        assertThat(filtered).isNotSameAs(pred)
        verify(recordsService, never()).getAtts(any<Collection<EntityRef>>(), any<Map<String, *>>())
    }
}
