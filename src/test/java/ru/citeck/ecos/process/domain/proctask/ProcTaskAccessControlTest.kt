package ru.citeck.ecos.process.domain.proctask

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.camunda.bpm.engine.RepositoryService
import org.camunda.bpm.engine.RuntimeService
import org.camunda.bpm.engine.TaskService
import org.camunda.bpm.engine.impl.util.ClockUtil
import org.camunda.bpm.model.bpmn.Bpmn
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.kotlin.any
import org.mockito.kotlin.reset
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.cache.CacheManager
import org.springframework.test.context.bean.override.mockito.MockitoBean
import ru.citeck.ecos.commons.data.MLText
import ru.citeck.ecos.commons.data.ObjectData
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.model.lib.delegation.dto.AuthDelegation
import ru.citeck.ecos.model.lib.delegation.service.DelegationService
import ru.citeck.ecos.process.EprocApp
import ru.citeck.ecos.process.domain.bpmn.api.records.BpmnProcessRecords
import ru.citeck.ecos.process.domain.bpmn.engine.camunda.BPMN_DOCUMENT_REF
import ru.citeck.ecos.process.domain.bpmn.engine.camunda.BPMN_DOCUMENT_TYPE
import ru.citeck.ecos.process.domain.bpmn.engine.camunda.BPMN_NAME_ML
import ru.citeck.ecos.process.domain.bpmn.engine.camunda.BPMN_TASK_COMPLETED_BY
import ru.citeck.ecos.process.domain.proctask.api.records.CHANGE_OWNER_ACTION_ATT
import ru.citeck.ecos.process.domain.proctask.api.records.CHANGE_OWNER_ATT
import ru.citeck.ecos.process.domain.proctask.api.records.CHANGE_OWNER_RECORD_ACTION_CLAIM
import ru.citeck.ecos.process.domain.proctask.api.records.CHANGE_OWNER_USER_ATT
import ru.citeck.ecos.process.domain.proctask.api.records.ProcHistoricTaskRecords
import ru.citeck.ecos.process.domain.proctask.api.records.ProcTaskRecords
import ru.citeck.ecos.process.domain.proctask.config.PROC_HISTORIC_TASKS_DTO_CONVERTER_CACHE_KEY
import ru.citeck.ecos.process.domain.proctask.config.PROC_TASKS_DTO_CONVERTER_CACHE_KEY
import ru.citeck.ecos.process.domain.proctask.service.ATT_CURRENT_USER_WITH_AUTH
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskAccessService
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskSqlQueryBuilder.Companion.ATT_ACTOR
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskSqlQueryBuilder.Companion.ATT_DOCUMENT
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskSqlQueryBuilder.Companion.ATT_DOCUMENT_TYPE
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskSqlQueryBuilder.Companion.ATT_MAIN_DOCUMENT_REF
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskSqlQueryBuilder.Companion.ATT_NAME
import ru.citeck.ecos.process.domain.proctask.service.TASK_OWNERSHIP_REASSIGN_ALLOWED_GROUP
import ru.citeck.ecos.records2.RecordConstants
import ru.citeck.ecos.records2.predicate.PredicateService
import ru.citeck.ecos.records2.predicate.model.Predicate
import ru.citeck.ecos.records2.predicate.model.Predicates
import ru.citeck.ecos.records2.predicate.model.ValuePredicate
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.atts.dto.RecordAtts
import ru.citeck.ecos.records3.record.atts.value.AttValue
import ru.citeck.ecos.records3.record.dao.AbstractRecordsDao
import ru.citeck.ecos.records3.record.dao.atts.RecordsAttsDao
import ru.citeck.ecos.records3.record.dao.query.RecordsQueryDao
import ru.citeck.ecos.records3.record.dao.query.dto.query.QueryPage
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.records3.record.dao.query.dto.res.RecsQueryRes
import ru.citeck.ecos.webapp.api.constants.AppName
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.lib.spring.test.extension.EcosSpringExtension
import java.time.Instant
import java.util.Date
import java.util.Locale

@ExtendWith(EcosSpringExtension::class)
@SpringBootTest(classes = [EprocApp::class])
class ProcTaskAccessControlTest {

    @Autowired
    private lateinit var repositoryService: RepositoryService

    @Autowired
    private lateinit var runtimeService: RuntimeService

    @Autowired
    private lateinit var taskService: TaskService

    @Autowired
    private lateinit var recordsService: RecordsService

    @Autowired
    private lateinit var cacheManager: CacheManager

    @MockitoBean
    private lateinit var delegationService: DelegationService

    private val deployments = mutableListOf<String>()
    private val readableDocsByUser = mutableMapOf<String, MutableSet<String>>()
    private val personManagers = mutableMapOf<String, String>()

    companion object {
        private const val PROC_KEY = "task-access-control-test-proc"
        private const val DOC_SOURCE = "access-test-doc"

        private const val USER_FET = "fet"
        private const val USER_DIRECTOR = "director"
        private const val USER_ACCOUNTANT = "accountant"
        private const val USER_DELEGATE = "delegate"
        private const val USER_BOSS = "boss"
        private const val USER_SUB_1 = "sub1"
        private const val USER_SUB_2 = "sub2"
        private const val USER_READER = "reader"
        private const val USER_REASSIGNER = "reassigner"
        private const val USER_CYCLE_A = "cycleA"
        private const val USER_CYCLE_B = "cycleB"

        private const val GROUP_ACCOUNTANT = "GROUP_company-accountant"
        private const val GROUP_EVERYONE = "GROUP_EVERYONE"

        private val DOC_CONTRACT = EntityRef.create(AppName.EPROC, DOC_SOURCE, "contract-46")
        private val DOC_PUBLIC = EntityRef.create(AppName.EPROC, DOC_SOURCE, "public-doc")
        private val DOC_CHILD = EntityRef.create(AppName.EPROC, DOC_SOURCE, "child-doc")
        private val DOC_MAIN = EntityRef.create(AppName.EPROC, DOC_SOURCE, "main-doc")
        private val DOC_SECRET = EntityRef.create(AppName.EPROC, DOC_SOURCE, "secret-doc")
    }

    @BeforeEach
    fun setUp() {
        clearCaches()
        reset(delegationService)
        whenever(delegationService.getActiveAuthDelegations(any(), any())).thenReturn(emptyList())

        readableDocsByUser.clear()
        personManagers.clear()

        registerDocumentDao()
        registerPersonDao()

        AuthContext.runAsSystem {
            deployments += repositoryService.createDeployment()
                .addModelInstance(
                    "$PROC_KEY.bpmn",
                    Bpmn.createExecutableProcess(PROC_KEY)
                        .startEvent()
                        .userTask("approvalTask")
                        .name("Approval by director")
                        .endEvent()
                        .done()
                )
                .deploy()
                .id
        }
    }

    @AfterEach
    fun tearDown() {
        ClockUtil.reset()
        AuthContext.runAsSystem {
            deployments.reversed().forEach { repositoryService.deleteDeployment(it, true) }
            deployments.clear()
            taskService.createTaskQuery().list().forEach { task ->
                if (task.processInstanceId == null) {
                    taskService.deleteTask(task.id, true)
                }
            }
        }
        clearCaches()
    }

    @Test
    fun `stranger cannot read foreign task by id or find it via proc-task or wftask search`() {
        personManagers[USER_DIRECTOR] = USER_BOSS

        val (procId, groupTaskId) = startTask(
            name = "Approval by director",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            candidateGroups = listOf(GROUP_ACCOUNTANT)
        )
        val (_, directTaskId) = startTask(
            name = "Approval by director direct",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            assignee = USER_DIRECTOR
        )
        grantDocRead(USER_FET, DOC_PUBLIC)

        AuthContext.runAsFull(USER_FET, listOf(GROUP_EVERYONE)) {
            // Direct read by id via proc-task and wftask returns empty record
            for (source in listOf(ProcTaskRecords.ID, "wftask")) {
                val atts = recordsService.getAtts(
                    EntityRef.create(AppName.EPROC, source, groupTaskId),
                    listOf("name", "documentRef?id", "actors[]?json", "permissions._has.Read?bool!")
                )
                assertThat(atts.getAtt("name").asText()).isEmpty()
                assertThat(atts.getAtt("documentRef?id").asText()).isEmpty()
                assertThat(atts.getAtt("actors[]?json").asList(Any::class.java)).isEmpty()
                assertThat(atts.getAtt("permissions._has.Read?bool!").asBoolean()).isFalse()
            }

            // Mutating foreign task vs nonexistent task produces the same denial (no existence oracle)
            for (targetId in listOf(groupTaskId, "nonexistent-task-id")) {
                val att = RecordAtts(EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, targetId))
                att.setAtt("outcome_approve", true)
                assertThatThrownBy { recordsService.mutate(att) }
                    .isInstanceOf(IllegalStateException::class.java)
                    .hasMessageContaining("not found or access denied")
            }

            // Search with various predicates never returns foreign tasks or leaks totalCount
            val queries = listOf(
                Predicates.contains(ATT_NAME, "Approval by director"),
                Predicates.not(Predicates.eq(ATT_NAME, "zzz")),
                Predicates.alwaysTrue(),
                Predicates.eq(ATT_ACTOR, USER_DIRECTOR),
                Predicates.inVals(ATT_ACTOR, listOf(USER_DIRECTOR, USER_FET)),
                Predicates.eq(ProcTaskAccessService.ATT_ACTOR_MANAGER, USER_BOSS),
                Predicates.eq("unknownField", "anything"),
                Predicates.eq(ATT_DOCUMENT, DOC_CONTRACT.toString()),
                Predicates.not(Predicates.eq(ATT_DOCUMENT, DOC_PUBLIC.toString())),
                Predicates.not(Predicates.eq(ATT_ACTOR, ATT_CURRENT_USER_WITH_AUTH)),
                Predicates.inVals(ATT_DOCUMENT_TYPE, emptyList<String>()),
                // OR with a readable document must NOT bypass the restriction
                Predicates.or(
                    Predicates.eq(ATT_DOCUMENT, DOC_PUBLIC.toString()),
                    Predicates.contains(ATT_NAME, "Approval")
                )
            )
            for (predicate in queries) {
                val res = queryProcTasks(predicate)
                assertThat(res.getRecords()).describedAs("predicate=$predicate").isEmpty()
                assertThat(res.getTotalCount()).describedAs("totalCount for predicate=$predicate").isZero()
            }

            // wftask proxy by process instance ref without actor=$CURRENT must not leak tasks
            val byProcess = queryWfTasks(
                mapOf(
                    "active" to true,
                    "document" to EntityRef.create(AppName.EPROC, BpmnProcessRecords.ID, procId).toString()
                )
            )
            assertThat(byProcess.getRecords()).isEmpty()
            assertThat(byProcess.getTotalCount()).isZero()

            // wftask proxy with only active=true must not leak tasks
            val allActive = queryWfTasks(mapOf("active" to true))
            assertThat(allActive.getRecords()).isEmpty()
            assertThat(allActive.getTotalCount()).isZero()
        }

        // Admin still sees all tasks and accurate totalCount
        AuthContext.runAsFull("adminUser", listOf(AuthRole.ADMIN)) {
            val adminRes = queryProcTasks(Predicates.alwaysTrue())
            assertThat(adminRes.getRecords().map { it.getLocalId() })
                .containsExactlyInAnyOrder(groupTaskId, directTaskId)
            assertThat(adminRes.getTotalCount()).isEqualTo(2)

            val atts = recordsService.getAtts(
                EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, groupTaskId),
                listOf("name", "permissions._has.Read?bool!")
            )
            assertThat(atts.getAtt("name").asText()).isEqualTo("Approval by director")
            assertThat(atts.getAtt("permissions._has.Read?bool!").asBoolean()).isTrue()
        }
    }

    @Test
    fun `actors and candidate group members see only their own tasks and exact totalCount`() {
        val (_, directorTask) = startTask(
            name = "Director review",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            assignee = USER_DIRECTOR
        )
        val (_, groupTask) = startTask(
            name = "Accountant group task",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            candidateGroups = listOf(GROUP_ACCOUNTANT)
        )
        val (_, candidateUserTask) = startTask(
            name = "Accountant candidate user task",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            candidateUsers = listOf(USER_ACCOUNTANT)
        )
        val (_, claimedGroupTask) = startTask(
            name = "Claimed by director",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            assignee = USER_DIRECTOR,
            candidateGroups = listOf(GROUP_ACCOUNTANT)
        )

        AuthContext.runAsFull(USER_ACCOUNTANT, listOf(GROUP_ACCOUNTANT, GROUP_EVERYONE)) {
            val res = queryProcTasks(Predicates.not(Predicates.eq(ATT_NAME, "zzz")))
            assertThat(res.getRecords().map { it.getLocalId() })
                .containsExactlyInAnyOrder(groupTask, candidateUserTask)
            assertThat(res.getTotalCount()).isEqualTo(2)

            // Paginated query (maxItems <= matching tasks) exercises SQL COUNT(DISTINCT task.ID_) with TextArrayParam
            val page1 = queryProcTasks(
                Predicates.not(Predicates.eq(ATT_NAME, "zzz")),
                QueryPage(1, 0, null)
            )
            assertThat(page1.getRecords()).hasSize(1)
            assertThat(page1.getTotalCount()).isEqualTo(2)

            val countOnly = queryProcTasks(
                Predicates.not(Predicates.eq(ATT_NAME, "zzz")),
                QueryPage(0, 0, null)
            )
            assertThat(countOnly.getRecords()).isEmpty()
            assertThat(countOnly.getTotalCount()).isEqualTo(2)

            // Array $CURRENT in IN predicate matches current user's tasks, not orphan tasks
            val arrayCurrentRes = queryProcTasks(
                Predicates.inVals(ATT_ACTOR, listOf(ATT_CURRENT_USER_WITH_AUTH))
            )
            assertThat(arrayCurrentRes.getRecords().map { it.getLocalId() })
                .containsExactlyInAnyOrder(groupTask, candidateUserTask)

            // Batch read preserves positional nulls for unauthorized and nonexistent tasks
            val batch = recordsService.getAtts(
                listOf(
                    EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, groupTask),
                    EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, directorTask),
                    EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, "nonexistent-task-id"),
                    EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, claimedGroupTask),
                    EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, candidateUserTask)
                ),
                listOf("name", "permissions._has.Read?bool!")
            )
            assertThat(batch[0].getAtt("name").asText()).isEqualTo("Accountant group task")
            assertThat(batch[0].getAtt("permissions._has.Read?bool!").asBoolean()).isTrue()
            assertThat(batch[1].getAtt("name").asText()).isEmpty()
            assertThat(batch[2].getAtt("name").asText()).isEmpty()
            assertThat(batch[3].getAtt("name").asText()).isEmpty()
            assertThat(batch[4].getAtt("name").asText()).isEqualTo("Accountant candidate user task")
        }
    }

    @Test
    fun `active delegate sees only delegated document types and cannot bypass via documentType filter`() {
        val (_, contractTask) = startTask(
            name = "Contract approval",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            assignee = USER_DIRECTOR
        )
        val (_, secretTask) = startTask(
            name = "Secret approval",
            documentRef = DOC_SECRET,
            documentType = "secret",
            assignee = USER_DIRECTOR
        )
        val (_, groupDelegatedTask) = startTask(
            name = "Delegated group task",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            candidateGroups = listOf(GROUP_ACCOUNTANT)
        )
        val (_, blankDocTypeTask) = startTask(
            name = "Blank docType task",
            documentRef = DOC_SECRET,
            documentType = "",
            assignee = USER_BOSS
        )
        // Orphan task with no assignee and no candidates
        val orphanTask = taskService.newTask()
        orphanTask.name = "Orphan task"
        taskService.saveTask(orphanTask)

        whenever(delegationService.getActiveAuthDelegations(USER_DELEGATE, emptyList())).thenReturn(
            listOf(
                AuthDelegation(
                    delegator = USER_DIRECTOR,
                    delegatedTypes = setOf("contract"),
                    delegatedAuthorities = setOf(USER_DIRECTOR, GROUP_ACCOUNTANT)
                ),
                // All-types delegation must still exclude tasks with blank documentType
                AuthDelegation(
                    delegator = USER_BOSS,
                    delegatedTypes = emptySet(),
                    delegatedAuthorities = setOf(USER_BOSS)
                ),
                // Role-only (including EntityRef-formatted role) delegation must never match unassigned orphan tasks
                AuthDelegation(
                    delegator = "someone",
                    delegatedTypes = emptySet(),
                    delegatedAuthorities = setOf(AuthRole.USER, "emodel/authority-role@ROLE_USER")
                )
            )
        )
        whenever(delegationService.getActiveAuthDelegations(USER_DELEGATE, listOf("contract"))).thenReturn(
            listOf(
                AuthDelegation(
                    delegator = USER_DIRECTOR,
                    delegatedTypes = setOf("contract"),
                    delegatedAuthorities = setOf(USER_DIRECTOR, GROUP_ACCOUNTANT)
                )
            )
        )
        whenever(delegationService.getActiveAuthDelegations(USER_DELEGATE, listOf("secret"))).thenReturn(emptyList())

        AuthContext.runAsFull(USER_DELEGATE, listOf(GROUP_EVERYONE)) {
            val allVisible = queryProcTasks(Predicates.alwaysTrue())
            assertThat(allVisible.getRecords().map { it.getLocalId() })
                .containsExactlyInAnyOrder(contractTask, groupDelegatedTask)
            assertThat(allVisible.getTotalCount()).isEqualTo(2)

            // Must NOT bypass delegatedTypes restriction when querying documentType = secret
            val bypassAttempt = queryProcTasks(Predicates.eq(ATT_DOCUMENT_TYPE, "secret"))
            assertThat(bypassAttempt.getRecords()).isEmpty()
            assertThat(bypassAttempt.getTotalCount()).isZero()

            // Direct read allowed for delegated contract tasks, denied for secret, blank docType, and orphan tasks
            assertThat(
                recordsService.getAtt(EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, contractTask), "name").asText()
            ).isEqualTo("Contract approval")
            assertThat(
                recordsService.getAtt(
                    EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, groupDelegatedTask),
                    "name"
                ).asText()
            ).isEqualTo("Delegated group task")
            assertThat(
                recordsService.getAtt(EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, secretTask), "name").asText()
            ).isEmpty()
            assertThat(
                recordsService.getAtt(
                    EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, blankDocTypeTask),
                    "name"
                ).asText()
            ).isEmpty()
            assertThat(
                recordsService.getAtt(EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, orphanTask.id), "name").asText()
            ).isEmpty()
        }
    }

    @Test
    fun `manager sees direct and transitive subordinate tasks and handles cyclic org hierarchy safely`() {
        personManagers[USER_SUB_1] = USER_BOSS
        personManagers[USER_SUB_2] = USER_SUB_1
        // Cyclic manager references
        personManagers[USER_CYCLE_A] = USER_CYCLE_B
        personManagers[USER_CYCLE_B] = USER_CYCLE_A

        val (_, sub1Task) = startTask(
            name = "Sub1 task",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            assignee = USER_SUB_1
        )
        val (_, sub2Task) = startTask(
            name = "Sub2 task",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            candidateUsers = listOf(USER_SUB_2)
        )
        val (_, foreignTask) = startTask(
            name = "Foreign task",
            documentRef = DOC_SECRET,
            documentType = "secret",
            assignee = USER_DIRECTOR
        )

        AuthContext.runAsFull(USER_BOSS, listOf(GROUP_EVERYONE)) {
            // Subordinates journal predicate
            val subordinatesJournal = queryProcTasks(
                Predicates.eq(ProcTaskAccessService.ATT_ACTOR_MANAGER, ATT_CURRENT_USER_WITH_AUTH)
            )
            assertThat(subordinatesJournal.getRecords().map { it.getLocalId() })
                .containsExactlyInAnyOrder(sub1Task, sub2Task)
            assertThat(subordinatesJournal.getTotalCount()).isEqualTo(2)

            // General search without actorManager also returns subordinate tasks only
            val generalSearch = queryProcTasks(Predicates.contains(ATT_NAME, "task"))
            assertThat(generalSearch.getRecords().map { it.getLocalId() })
                .containsExactlyInAnyOrder(sub1Task, sub2Task)
            assertThat(generalSearch.getTotalCount()).isEqualTo(2)

            // Direct read by ID succeeds for subordinates even without doc read permission, denied for foreign task
            assertThat(
                recordsService.getAtt(EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, sub1Task), "name").asText()
            ).isEqualTo("Sub1 task")
            assertThat(
                recordsService.getAtt(
                    EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, sub2Task),
                    "permissions._has.Read?bool!"
                ).asBoolean()
            ).isTrue()
            assertThat(
                recordsService.getAtt(EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, foreignTask), "name").asText()
            ).isEmpty()
        }

        // Cyclic hierarchy does not hang or overflow stack
        val (_, cycleBTask) = startTask(
            name = "Cycle B task",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            assignee = USER_CYCLE_B
        )
        AuthContext.runAsFull(USER_CYCLE_A, listOf(GROUP_EVERYONE)) {
            val res = queryProcTasks(Predicates.alwaysTrue())
            assertThat(res.getRecords().map { it.getLocalId() }).containsExactly(cycleBTask)
        }
    }

    @Test
    fun `document reader sees tasks on readable documentRef and mainDocumentRef but not on unreadable documents`() {
        val (publicProcId, publicTask) = startTask(
            name = "Public doc task",
            documentRef = DOC_PUBLIC,
            documentType = "contract",
            assignee = USER_DIRECTOR
        )
        val (_, childTask) = startTask(
            name = "Child doc task",
            documentRef = DOC_CHILD,
            mainDocumentRef = DOC_MAIN,
            documentType = "contract",
            assignee = USER_DIRECTOR
        )
        val (_, secretForeignTask) = startTask(
            name = "Secret foreign task",
            documentRef = DOC_SECRET,
            documentType = "contract",
            assignee = USER_DIRECTOR
        )
        val (_, secretOwnTask) = startTask(
            name = "Secret own task",
            documentRef = DOC_SECRET,
            documentType = "contract",
            assignee = USER_READER
        )

        grantDocRead(USER_READER, DOC_PUBLIC)
        grantDocRead(USER_READER, DOC_MAIN)

        AuthContext.runAsFull(USER_READER, listOf(GROUP_EVERYONE)) {
            // Document card "Current tasks" widget via wftask (document without actor)
            val widgetRes = queryWfTasks(mapOf("active" to true, "document" to DOC_PUBLIC.toString()))
            assertThat(widgetRes.getRecords().map { it.getLocalId() }).containsExactly(publicTask)
            assertThat(widgetRes.getTotalCount()).isEqualTo(1)

            // Main document card sees child task via mainDocumentRef and can read its attributes
            val mainWidgetRes = queryWfTasks(mapOf("active" to true, "document" to DOC_MAIN.toString()))
            assertThat(mainWidgetRes.getRecords().map { it.getLocalId() }).containsExactly(childTask)
            assertThat(
                recordsService.getAtt(EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, childTask), "name").asText()
            ).isEqualTo("Child doc task")

            // wftask by process instance id works when user can read the document
            val procWidgetRes = queryWfTasks(
                mapOf(
                    "active" to true,
                    "document" to EntityRef.create(AppName.EPROC, BpmnProcessRecords.ID, publicProcId).toString()
                )
            )
            assertThat(procWidgetRes.getRecords().map { it.getLocalId() }).containsExactly(publicTask)

            // Mixed IN list: returns tasks of readable doc + own task on forbidden doc, excludes foreign task on forbidden doc
            val mixedRes = queryProcTasks(
                Predicates.inVals(ATT_DOCUMENT, listOf(DOC_PUBLIC.toString(), DOC_SECRET.toString()))
            )
            assertThat(mixedRes.getRecords().map { it.getLocalId() })
                .containsExactlyInAnyOrder(publicTask, secretOwnTask)
            assertThat(mixedRes.getTotalCount()).isEqualTo(2)

            // Direct read of foreign task on unreadable doc is denied
            assertThat(
                recordsService.getAtt(
                    EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, secretForeignTask),
                    "name"
                ).asText()
            ).isEmpty()

            // wftask with actor=$CURRENT on document and process works as expected
            val docForCurrentRes = queryWfTasks(
                mapOf("active" to true, "document" to DOC_SECRET.toString(), "actor" to ATT_CURRENT_USER_WITH_AUTH)
            )
            assertThat(docForCurrentRes.getRecords().map { it.getLocalId() }).containsExactly(secretOwnTask)

            val procForCurrentRes = queryWfTasks(
                mapOf(
                    "active" to true,
                    "document" to EntityRef.create(AppName.EPROC, BpmnProcessRecords.ID, publicProcId).toString(),
                    "actor" to ATT_CURRENT_USER_WITH_AUTH
                )
            )
            assertThat(procForCurrentRes.getRecords()).isEmpty()

            // Direct read of task on readable doc is allowed with Read=true, Reassign=false, Write=false
            val publicAtts = recordsService.getAtts(
                EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, publicTask),
                listOf(
                    "name",
                    "permissions._has.Read?bool!",
                    "permissions._has.Reassign?bool!",
                    "permissions._has.Write?bool!"
                )
            )
            assertThat(publicAtts.getAtt("name").asText()).isEqualTo("Public doc task")
            assertThat(publicAtts.getAtt("permissions._has.Read?bool!").asBoolean()).isTrue()
            assertThat(publicAtts.getAtt("permissions._has.Reassign?bool!").asBoolean()).isFalse()
            assertThat(publicAtts.getAtt("permissions._has.Write?bool!").asBoolean()).isFalse()
        }
    }

    @Test
    fun `reassign allowed group does not grant global read or hijack of unreadable tasks`() {
        val (_, secretTask) = startTask(
            name = "Secret task",
            documentRef = DOC_SECRET,
            documentType = "contract",
            assignee = USER_DIRECTOR
        )
        val (_, publicTask) = startTask(
            name = "Public task",
            documentRef = DOC_PUBLIC,
            documentType = "contract",
            assignee = USER_DIRECTOR
        )
        grantDocRead(USER_REASSIGNER, DOC_PUBLIC)

        AuthContext.runAsFull(USER_REASSIGNER, listOf(TASK_OWNERSHIP_REASSIGN_ALLOWED_GROUP, GROUP_EVERYONE)) {
            assertThat(queryProcTasks(Predicates.alwaysTrue()).getRecords()).isEmpty()
            assertThat(
                recordsService.getAtt(EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, secretTask), "name").asText()
            ).isEmpty()

            // Cannot hijack unreadable task via changeOwner mutation
            val hijackAtt = RecordAtts(EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, secretTask))
            hijackAtt.setAtt(
                CHANGE_OWNER_ATT,
                ObjectData.create(
                    mapOf(
                        CHANGE_OWNER_ACTION_ATT to CHANGE_OWNER_RECORD_ACTION_CLAIM,
                        CHANGE_OWNER_USER_ATT to USER_REASSIGNER
                    )
                )
            )
            assertThatThrownBy { recordsService.mutate(hijackAtt) }
                .isInstanceOf(IllegalStateException::class.java)

            // Reassigner still has Read and Reassign on readable document task
            val publicAtts = recordsService.getAtts(
                EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, publicTask),
                listOf("name", "permissions._has.Read?bool!", "permissions._has.Reassign?bool!")
            )
            assertThat(publicAtts.getAtt("name").asText()).isEqualTo("Public task")
            assertThat(publicAtts.getAtt("permissions._has.Read?bool!").asBoolean()).isTrue()
            assertThat(publicAtts.getAtt("permissions._has.Reassign?bool!").asBoolean()).isTrue()
        }

        // Verify secretTask assignee was not hijacked
        AuthContext.runAsSystem {
            assertThat(taskService.createTaskQuery().taskId(secretTask).singleResult().assignee)
                .isEqualTo(USER_DIRECTOR)
        }
    }

    @Test
    fun `historic task read by id enforces access control including mainDocumentRef and exposes modified timestamp`() {
        personManagers[USER_SUB_1] = USER_BOSS
        grantDocRead(USER_READER, DOC_CONTRACT)
        grantDocRead(USER_READER, DOC_MAIN)

        val (_, taskId) = startTask(
            name = "Completed approval",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            assignee = USER_DIRECTOR
        )
        val (_, childTaskId) = startTask(
            name = "Completed child approval",
            documentRef = DOC_CHILD,
            mainDocumentRef = DOC_MAIN,
            documentType = "contract",
            assignee = USER_DIRECTOR
        )
        val (_, secretTaskId) = startTask(
            name = "Completed secret approval",
            documentRef = DOC_SECRET,
            documentType = "contract",
            assignee = USER_DIRECTOR
        )
        AuthContext.runAsSystem {
            taskService.setVariableLocal(taskId, BPMN_TASK_COMPLETED_BY, USER_SUB_1)
            taskService.complete(taskId)
            taskService.setVariableLocal(childTaskId, BPMN_TASK_COMPLETED_BY, USER_DIRECTOR)
            taskService.complete(childTaskId)
            taskService.setVariableLocal(secretTaskId, BPMN_TASK_COMPLETED_BY, USER_DIRECTOR)
            taskService.complete(secretTaskId)
        }

        val historicRef = EntityRef.create(AppName.EPROC, ProcHistoricTaskRecords.ID, taskId)
        val childHistoricRef = EntityRef.create(AppName.EPROC, ProcHistoricTaskRecords.ID, childTaskId)
        val secretHistoricRef = EntityRef.create(AppName.EPROC, ProcHistoricTaskRecords.ID, secretTaskId)
        val missingHistoricRef = EntityRef.create(AppName.EPROC, ProcHistoricTaskRecords.ID, "nonexistent-historic-id")

        // Stranger cannot read completed task by ID
        AuthContext.runAsFull(USER_FET, listOf(GROUP_EVERYONE)) {
            val atts = recordsService.getAtts(historicRef, listOf("name", "completedBy", RecordConstants.ATT_MODIFIED))
            assertThat(atts.getAtt("name").asText()).isEmpty()
            assertThat(atts.getAtt("completedBy").asText()).isEmpty()
            assertThat(atts.getAtt(RecordConstants.ATT_MODIFIED).asText()).isEmpty()
        }

        // Document reader can read historic task via mainDocumentRef and batch read preserves nulls
        AuthContext.runAsFull(USER_READER, listOf(GROUP_EVERYONE)) {
            val batch = recordsService.getAtts(
                listOf(childHistoricRef, secretHistoricRef, missingHistoricRef),
                listOf("name", "permissions._has.Read?bool!")
            )
            assertThat(batch[0].getAtt("name").asText()).isEqualTo("Completed child approval")
            assertThat(batch[0].getAtt("permissions._has.Read?bool!").asBoolean()).isTrue()
            assertThat(batch[1].getAtt("name").asText()).isEmpty()
            assertThat(batch[2].getAtt("name").asText()).isEmpty()
        }

        // Completer, assignee, manager of completer, document reader, and admin can read it
        for ((user, authorities) in listOf(
            USER_SUB_1 to listOf(GROUP_EVERYONE),
            USER_DIRECTOR to listOf(GROUP_EVERYONE),
            USER_BOSS to listOf(GROUP_EVERYONE),
            USER_READER to listOf(GROUP_EVERYONE),
            "adminUser" to listOf(AuthRole.ADMIN)
        )) {
            AuthContext.runAsFull(user, authorities) {
                val atts = recordsService.getAtts(
                    historicRef,
                    listOf("name", "completedBy", RecordConstants.ATT_MODIFIED, "ended")
                )
                assertThat(atts.getAtt("name").asText()).describedAs("user=$user").isEqualTo("Completed approval")
                assertThat(atts.getAtt("completedBy").asText()).describedAs("user=$user").isEqualTo(USER_SUB_1)
                assertThat(atts.getAtt(RecordConstants.ATT_MODIFIED).asText()).isEqualTo(atts.getAtt("ended").asText())
                assertThat(Instant.parse(atts.getAtt(RecordConstants.ATT_MODIFIED).asText())).isAfter(Instant.EPOCH)
            }
        }
    }

    @Test
    fun `active task exposes modified attribute reflecting task lastUpdated`() {
        val createdAt = Instant.parse("2026-10-01T10:00:00Z")
        val updatedAt = Instant.parse("2026-10-01T12:30:00Z")

        ClockUtil.setCurrentTime(Date.from(createdAt))
        val (_, taskId) = startTask(
            name = "Active task with modified",
            documentRef = DOC_PUBLIC,
            documentType = "contract",
            assignee = USER_DIRECTOR
        )

        ClockUtil.setCurrentTime(Date.from(updatedAt))
        AuthContext.runAsSystem {
            val task = taskService.createTaskQuery().taskId(taskId).singleResult()
            task.priority = 1
            taskService.saveTask(task)
        }
        clearCaches()

        AuthContext.runAsFull(USER_DIRECTOR, listOf(GROUP_EVERYONE)) {
            val atts = recordsService.getAtts(
                EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, taskId),
                listOf(RecordConstants.ATT_CREATED, RecordConstants.ATT_MODIFIED)
            )
            val created = Instant.parse(atts.getAtt(RecordConstants.ATT_CREATED).asText())
            val modified = Instant.parse(atts.getAtt(RecordConstants.ATT_MODIFIED).asText())
            assertThat(created).isEqualTo(createdAt)
            assertThat(modified).isEqualTo(updatedAt)
            assertThat(modified).isAfter(created)
        }
    }

    @Test
    fun `alfresco task ref still resolves through alfresco delegate including standalone modified`() {
        val alfTaskLocalId = "workspace://SpacesStore/alf-task-1"
        val alfModified = "2026-10-05T14:30:00Z"
        recordsService.register(object : AbstractRecordsDao(), RecordsAttsDao {
            override fun getId() = "alfresco/"

            override fun getRecordsAtts(recordIds: List<String>): List<Any> {
                return recordIds.map {
                    mapOf(
                        "cm:title" to "Alfresco Task Title",
                        "bpm:startDate" to "2026-10-01T10:00:00",
                        RecordConstants.ATT_MODIFIED to alfModified,
                        "bpm:priority" to 2
                    )
                }
            }
        })

        try {
            AuthContext.runAsFull(USER_FET, listOf(GROUP_EVERYONE)) {
                val atts = recordsService.getAtts(
                    EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, alfTaskLocalId),
                    listOf("disp", "priority")
                )
                assertThat(atts.getAtt("disp").asText()).isEqualTo("Alfresco Task Title")
                assertThat(atts.getAtt("priority").asInt()).isEqualTo(2)

                // Querying _modified alone must pass through Alfresco's _modified value
                val modifiedOnly = recordsService.getAtt(
                    EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, alfTaskLocalId),
                    RecordConstants.ATT_MODIFIED
                ).asText()
                assertThat(modifiedOnly).isEqualTo(alfModified)
            }
        } finally {
            recordsService.unregister("alfresco/")
        }
    }

    @Test
    fun `manager who is also an active delegate sees own subordinate and delegated tasks including paginated count`() {
        personManagers[USER_SUB_1] = USER_BOSS

        val (_, bossOwnTask) = startTask(
            name = "Boss own task",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            assignee = USER_BOSS
        )
        val (_, subTask) = startTask(
            name = "Subordinate task",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            assignee = USER_SUB_1
        )
        val (_, delegatedContractTask) = startTask(
            name = "Director delegated contract task",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            assignee = USER_DIRECTOR
        )
        val (_, nonDelegatedSecretTask) = startTask(
            name = "Director secret task",
            documentRef = DOC_SECRET,
            documentType = "secret",
            assignee = USER_DIRECTOR
        )

        whenever(delegationService.getActiveAuthDelegations(USER_BOSS, emptyList())).thenReturn(
            listOf(
                AuthDelegation(
                    delegator = USER_DIRECTOR,
                    delegatedTypes = setOf("contract"),
                    delegatedAuthorities = setOf(USER_DIRECTOR)
                )
            )
        )
        whenever(delegationService.getActiveAuthDelegations(USER_BOSS, listOf("contract"))).thenReturn(
            listOf(
                AuthDelegation(
                    delegator = USER_DIRECTOR,
                    delegatedTypes = setOf("contract"),
                    delegatedAuthorities = setOf(USER_DIRECTOR)
                )
            )
        )
        whenever(delegationService.getActiveAuthDelegations(USER_BOSS, listOf("secret"))).thenReturn(emptyList())

        AuthContext.runAsFull(USER_BOSS, listOf(GROUP_EVERYONE)) {
            val allVisible = queryProcTasks(Predicates.contains(ATT_NAME, "task"))
            assertThat(allVisible.getRecords().map { it.getLocalId() })
                .containsExactlyInAnyOrder(bossOwnTask, subTask, delegatedContractTask)
            assertThat(allVisible.getTotalCount()).isEqualTo(3)

            // Exercises executeCountQuery with OR(actor=$CURRENT+delegation_var_cond, actor IN subordinates)
            val paginated = queryProcTasks(
                Predicates.contains(ATT_NAME, "task"),
                QueryPage(2, 0, null)
            )
            assertThat(paginated.getRecords()).hasSize(2)
            assertThat(paginated.getTotalCount()).isEqualTo(3)

            assertThat(
                recordsService.getAtt(
                    EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, nonDelegatedSecretTask),
                    "name"
                ).asText()
            ).isEmpty()
        }
    }

    @Test
    fun `task completed via mutate immediately disappears from proc-task cache and is readable via proc-historic-task`() {
        personManagers[USER_DELEGATE] = USER_BOSS
        grantDocRead(USER_READER, DOC_CONTRACT)

        val (_, taskId) = startTask(
            name = "Approval to complete",
            documentRef = DOC_CONTRACT,
            documentType = "contract",
            assignee = USER_DIRECTOR
        )

        whenever(delegationService.getActiveAuthDelegations(USER_DELEGATE, listOf("contract"))).thenReturn(
            listOf(
                AuthDelegation(
                    delegator = USER_DIRECTOR,
                    delegatedTypes = setOf("contract"),
                    delegatedAuthorities = setOf(USER_DIRECTOR)
                )
            )
        )

        val activeRef = EntityRef.create(AppName.EPROC, ProcTaskRecords.ID, taskId)
        val historicRef = EntityRef.create(AppName.EPROC, ProcHistoricTaskRecords.ID, taskId)

        // Warm actual task DTO cache before completion
        AuthContext.runAsFull(USER_DELEGATE, listOf(GROUP_EVERYONE)) {
            assertThat(recordsService.getAtt(activeRef, "name").asText()).isEqualTo("Approval to complete")

            // Complete through real ProcTaskRecords.mutate path without manual cache clearing
            val mutateAtts = RecordAtts(activeRef)
            mutateAtts.setAtt("outcome_approve", true)
            recordsService.mutate(mutateAtts)

            // Immediately after completion: active task is gone, historic task is readable
            assertThat(recordsService.getAtt(activeRef, "name").asText()).isEmpty()
            val histAtts = recordsService.getAtts(historicRef, listOf("name", "completedBy", RecordConstants.ATT_MODIFIED))
            assertThat(histAtts.getAtt("name").asText()).isEqualTo("Approval to complete")
            assertThat(histAtts.getAtt("completedBy").asText()).isEqualTo(USER_DELEGATE)
            assertThat(histAtts.getAtt(RecordConstants.ATT_MODIFIED).asText()).isNotBlank()
        }

        // Assignee, manager of completer, and document reader can immediately read historic task; stranger cannot
        for (allowedUser in listOf(USER_DIRECTOR, USER_BOSS, USER_READER)) {
            AuthContext.runAsFull(allowedUser, listOf(GROUP_EVERYONE)) {
                assertThat(recordsService.getAtt(historicRef, "name").asText())
                    .describedAs("allowedUser=$allowedUser")
                    .isEqualTo("Approval to complete")
            }
        }
        AuthContext.runAsFull(USER_FET, listOf(GROUP_EVERYONE)) {
            assertThat(recordsService.getAtt(historicRef, "name").asText()).isEmpty()
        }

        // Blank user cannot query proc-historic-task either
        AuthContext.runAsFull("", emptyList()) {
            val blankRes = queryHistoricTasks(Predicates.alwaysTrue())
            assertThat(blankRes.getRecords()).isEmpty()
            assertThat(blankRes.getTotalCount()).isZero()
        }
    }

    private fun startTask(
        name: String,
        documentRef: EntityRef,
        documentType: String,
        mainDocumentRef: EntityRef? = null,
        assignee: String? = null,
        candidateUsers: List<String> = emptyList(),
        candidateGroups: List<String> = emptyList()
    ): Pair<String, String> {
        return AuthContext.runAsSystem {
            val vars = mutableMapOf<String, Any?>(
                BPMN_DOCUMENT_REF to documentRef.toString(),
                BPMN_DOCUMENT_TYPE to documentType
            )
            if (mainDocumentRef != null) {
                vars[ATT_MAIN_DOCUMENT_REF] = mainDocumentRef.toString()
            }
            val process = runtimeService.startProcessInstanceByKey(PROC_KEY, vars)
            val task = taskService.createTaskQuery().processInstanceId(process.id).singleResult()
            task.name = name
            taskService.saveTask(task)
            taskService.setVariableLocal(task.id, BPMN_NAME_ML, MLText(Locale.ENGLISH to name))
            assignee?.let { taskService.setAssignee(task.id, it) }
            candidateUsers.forEach { taskService.addCandidateUser(task.id, it) }
            candidateGroups.forEach { taskService.addCandidateGroup(task.id, it) }
            process.id to task.id
        }
    }

    private fun queryProcTasks(
        predicate: Predicate,
        page: QueryPage = QueryPage(100, 0, null)
    ): RecsQueryRes<EntityRef> {
        return recordsService.query(
            RecordsQuery.create {
                withSourceId("${AppName.EPROC}/${ProcTaskRecords.ID}")
                withLanguage(PredicateService.LANGUAGE_PREDICATE)
                withQuery(predicate)
                withPage(page)
            }
        )
    }

    private fun queryHistoricTasks(predicate: Predicate): RecsQueryRes<EntityRef> {
        return recordsService.query(
            RecordsQuery.create {
                withSourceId("${AppName.EPROC}/${ProcHistoricTaskRecords.ID}")
                withLanguage(PredicateService.LANGUAGE_PREDICATE)
                withQuery(predicate)
                withPage(QueryPage(100, 0, null))
            }
        )
    }

    private fun queryWfTasks(query: Map<String, Any>): RecsQueryRes<EntityRef> {
        return recordsService.query(
            RecordsQuery.create {
                withSourceId("${AppName.EPROC}/wftask")
                withQuery(query)
                withPage(QueryPage(100, 0, null))
            }
        )
    }

    private fun grantDocRead(user: String, docRef: EntityRef) {
        readableDocsByUser.computeIfAbsent(user) { mutableSetOf() }.add(docRef.getLocalId())
    }

    private fun registerDocumentDao() {
        recordsService.register(object : AbstractRecordsDao(), RecordsAttsDao {
            override fun getId() = DOC_SOURCE

            override fun getRecordsAtts(recordIds: List<String>): List<Any> {
                return recordIds.map { id ->
                    object {
                        val permissions = object : AttValue {
                            override fun has(name: String): Boolean {
                                if (AuthContext.isRunAsSystemOrAdmin()) {
                                    return true
                                }
                                if ("Read".equals(name, ignoreCase = true)) {
                                    return readableDocsByUser[AuthContext.getCurrentUser()]?.contains(id) == true
                                }
                                return false
                            }
                        }
                    }
                }
            }
        })
    }

    private fun registerPersonDao() {
        recordsService.register(object : AbstractRecordsDao(), RecordsQueryDao {
            override fun getId() = "emodel/person"

            override fun queryRecords(recsQuery: RecordsQuery): RecsQueryRes<EntityRef> {
                val predicate = recsQuery.getQuery(Predicate::class.java)
                val matchedManagers = extractManagerRefs(predicate)
                val records = personManagers.entries
                    .filter { (_, mgr) -> EntityRef.create(AppName.EMODEL, "person", mgr) in matchedManagers }
                    .map { (person, _) -> EntityRef.create(AppName.EMODEL, "person", person) }
                return RecsQueryRes<EntityRef>().apply {
                    setRecords(records)
                    setTotalCount(records.size.toLong())
                }
            }
        })
    }

    private fun extractManagerRefs(predicate: Predicate): Set<EntityRef> {
        if (predicate is ValuePredicate && predicate.getAttribute() == "manager") {
            val value = predicate.getValue()
            return if (value.isArray()) {
                value.map { EntityRef.valueOf(it.asText()) }.toSet()
            } else {
                setOf(EntityRef.valueOf(value.asText()))
            }
        }
        return emptySet()
    }

    private fun clearCaches() {
        cacheManager.getCache(PROC_TASKS_DTO_CONVERTER_CACHE_KEY)?.clear()
        cacheManager.getCache(PROC_HISTORIC_TASKS_DTO_CONVERTER_CACHE_KEY)?.clear()
    }
}
