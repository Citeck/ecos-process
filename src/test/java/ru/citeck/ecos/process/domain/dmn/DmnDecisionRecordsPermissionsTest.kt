package ru.citeck.ecos.process.domain.dmn

import org.assertj.core.api.Assertions.assertThat
import org.camunda.bpm.engine.RepositoryService
import org.camunda.bpm.engine.repository.DecisionDefinition
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mockito.atMost
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.reset
import org.mockito.Mockito.spy
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.mockito.kotlin.any
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.mock.mockito.MockBean
import ru.citeck.ecos.commons.data.MLText
import ru.citeck.ecos.commons.utils.resource.ResourceUtils
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.model.lib.workspace.WorkspaceService
import ru.citeck.ecos.process.EprocApp
import ru.citeck.ecos.process.common.section.SectionType
import ru.citeck.ecos.process.domain.BpmnProcHelper
import ru.citeck.ecos.process.domain.CustomWorkspaceApi
import ru.citeck.ecos.process.domain.bpmn.engine.camunda.services.CamundaMyBatisExtension
import ru.citeck.ecos.process.domain.dmn.DMN_FORMAT
import ru.citeck.ecos.process.domain.dmn.DMN_PROC_TYPE
import ru.citeck.ecos.process.domain.dmn.api.records.DMN_DEF_RECORDS_SOURCE_ID
import ru.citeck.ecos.process.domain.dmn.api.records.DMN_RESOURCE_NAME_POSTFIX
import ru.citeck.ecos.process.domain.dmn.api.records.DmnDecisionRecords
import ru.citeck.ecos.process.domain.dmn.api.records.DmnDefActions
import ru.citeck.ecos.process.domain.proc.dto.NewProcessDefDto
import ru.citeck.ecos.process.domain.procdef.service.ProcDefService
import ru.citeck.ecos.records2.RecordConstants
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.RecordsServiceFactory
import ru.citeck.ecos.records3.record.atts.dto.RecordAtts
import ru.citeck.ecos.records3.record.dao.query.dto.query.QueryPage
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.records3.record.dao.query.dto.res.RecsQueryRes
import ru.citeck.ecos.webapp.api.constants.AppName
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.lib.perms.component.custom.CustomRecordPerms
import ru.citeck.ecos.webapp.lib.perms.component.custom.CustomRecordPermsApi
import ru.citeck.ecos.webapp.lib.perms.component.custom.CustomRecordPermsData
import ru.citeck.ecos.webapp.lib.spring.test.extension.EcosSpringExtension
import java.util.UUID

@ExtendWith(EcosSpringExtension::class)
@SpringBootTest(classes = [EprocApp::class])
class DmnDecisionRecordsPermissionsTest {

    companion object {
        private const val WS_A = "dmn-perm-ws-a"
        private const val WS_B = "dmn-perm-ws-b"

        private const val USER_WS_A = "dmnUserWsA"
        private const val USER_WS_B = "dmnUserWsB"
        private const val USER_READER = "dmnReaderUser"
        private const val USER_NO_PERMS = "dmnNoPermsUser"
        private const val USER_ADMIN = "dmnAdminUser"

        private const val GROUP_DMN_READERS = "GROUP_dmn_readers"

        private val DECISION_ATTS = listOf("id", "key", "name", "version", "definition?id")
    }

    @Autowired
    private lateinit var recordsService: RecordsService

    @Autowired
    private lateinit var recordsServiceFactory: RecordsServiceFactory

    @Autowired
    private lateinit var helper: BpmnProcHelper

    @Autowired
    private lateinit var workspaceApi: CustomWorkspaceApi

    @Autowired
    private lateinit var workspaceService: WorkspaceService

    @Autowired
    private lateinit var camundaRepositoryService: RepositoryService

    @Autowired
    private lateinit var camundaMyBatisExtension: CamundaMyBatisExtension

    @Autowired
    private lateinit var dmnDecisionRecords: DmnDecisionRecords

    @Autowired
    private lateinit var procDefService: ProcDefService

    @MockBean
    private lateinit var customPermsApi: CustomRecordPermsApi

    private val grants = HashMap<EntityRef, CustomRecordPerms>()
    private val createdSections = ArrayList<EntityRef>()
    private lateinit var baseDmnXml: String

    @BeforeEach
    fun setUp() {
        AuthContext.runAsSystem {
            helper.cleanDeployments()
            helper.cleanDefinitions()
        }
        grants.clear()
        createdSections.clear()
        workspaceApi.cleanUp()

        `when`(customPermsApi.getPerms(any())).thenAnswer {
            grants[it.arguments[0]] ?: CustomRecordPerms.EMPTY
        }

        baseDmnXml = ResourceUtils.getFile("classpath:test/dmn/simple-dmn-test.dmn.xml").readText()

        workspaceApi.setUserWorkspaces(USER_WS_A, setOf(WS_A))
        workspaceApi.setUserWorkspaces(USER_WS_B, setOf(WS_B))
        workspaceApi.setUserWorkspaces(USER_ADMIN, setOf(WS_A))
    }

    @AfterEach
    fun tearDown() {
        AuthContext.runAsSystem {
            helper.cleanDeployments()
            helper.cleanDefinitions()
            createdSections.forEach { recordsService.delete(it) }
        }
        createdSections.clear()
        grants.clear()
        workspaceApi.cleanUp()
    }

    @Test
    fun `system caller sees all decisions including orphans and respects explicit workspace filter`() {
        val globalDec = deployDmn(defId = "sys-global-def", decisionKey = "Decision_sys_global", workspace = "")
        val wsADec = deployDmn(defId = "sys-wsa-def", decisionKey = "Decision_sys_wsa", workspace = WS_A)
        val wsBDec = deployDmn(defId = "sys-wsb-def", decisionKey = "Decision_sys_wsb", workspace = WS_B)
        val orphanDec = deployOrphanDmn(resourceName = "orphan-only$DMN_RESOURCE_NAME_POSTFIX", decisionKey = "Decision_sys_orphan")

        AuthContext.runAsSystem {
            val allRes = queryDecisions()
            assertThat(allRes.getRecords()).containsExactlyInAnyOrder(
                decisionRef(globalDec.id),
                decisionRef(wsADec.id),
                decisionRef(wsBDec.id),
                decisionRef(orphanDec.id)
            )
            assertThat(allRes.getTotalCount()).isEqualTo(4)

            val wsARes = queryDecisions(workspaces = listOf(WS_A))
            assertThat(wsARes.getRecords()).containsExactly(decisionRef(wsADec.id))
            assertThat(wsARes.getTotalCount()).isEqualTo(1)

            val globalRes = queryDecisions(workspaces = listOf("default"))
            assertThat(globalRes.getRecords()).containsExactlyInAnyOrder(
                decisionRef(globalDec.id),
                decisionRef(orphanDec.id)
            )
            assertThat(globalRes.getTotalCount()).isEqualTo(2)

            val wsAAtts = recordsService.getAtts(decisionRef(wsADec.id), DECISION_ATTS)
            assertThat(wsAAtts["key"].asText()).isEqualTo("Decision_sys_wsa")
            assertThat(wsAAtts["version"].asInt()).isEqualTo(1)

            // Verify definition ref uses wsSysId:defId and resolves back to the exact ws-a dmn-def
            val defRef = EntityRef.valueOf(wsAAtts["definition?id"].asText())
            val expectedLocalId = workspaceService.addWsPrefixToId("sys-wsa-def", WS_A)
            assertThat(expectedLocalId).isEqualTo("$WS_A${CustomWorkspaceApi.WS_SYS_ID_POSTFIX}:sys-wsa-def")
            assertThat(defRef).isEqualTo(EntityRef.create(AppName.EPROC, DMN_DEF_RECORDS_SOURCE_ID, expectedLocalId))
            assertThat(recordsService.getAtt(defRef, "id").asText()).isEqualTo("sys-wsa-def")
            assertThat(recordsService.getAtt(defRef, "workspace").asText()).isEqualTo(WS_A)

            val orphanAtts = recordsService.getAtts(decisionRef(orphanDec.id), DECISION_ATTS)
            assertThat(orphanAtts["key"].asText()).isEqualTo("Decision_sys_orphan")
        }
    }

    @Test
    fun `workspace member can access own workspace decisions and cannot query or read foreign workspace decisions`() {
        val globalDec = deployDmn(defId = "ws-iso-global", decisionKey = "Decision_iso_global", workspace = "")
        val wsADec = deployDmn(defId = "ws-iso-a", decisionKey = "Decision_iso_a", workspace = WS_A)
        val wsBDec = deployDmn(defId = "ws-iso-b", decisionKey = "Decision_iso_b", workspace = WS_B)
        val orphanWsADec = deployOrphanDmn(
            resourceName = "${workspaceService.getWorkspaceSystemId(WS_A)}..orphan-wsa$DMN_RESOURCE_NAME_POSTFIX",
            decisionKey = "Decision_iso_orphan_wsa"
        )

        AuthContext.runAs(USER_WS_A, listOf(AuthRole.USER, "GROUP_all")) {
            val defaultQuery = queryDecisions()
            assertThat(defaultQuery.getRecords()).containsExactly(decisionRef(wsADec.id))
            assertThat(defaultQuery.getTotalCount()).isEqualTo(1)
            assertThat(defaultQuery.getHasMore()).isFalse()

            val ownWsQuery = queryDecisions(workspaces = listOf(WS_A))
            assertThat(ownWsQuery.getRecords()).containsExactly(decisionRef(wsADec.id))
            assertThat(ownWsQuery.getTotalCount()).isEqualTo(1)

            val mixedWsQuery = queryDecisions(workspaces = listOf(WS_A, WS_B))
            assertThat(mixedWsQuery.getRecords()).containsExactly(decisionRef(wsADec.id))
            assertThat(mixedWsQuery.getTotalCount()).isEqualTo(1)

            val foreignWsQuery = queryDecisions(workspaces = listOf(WS_B))
            assertThat(foreignWsQuery.getRecords()).isEmpty()
            assertThat(foreignWsQuery.getTotalCount()).isEqualTo(0)
            assertThat(foreignWsQuery.getHasMore()).isFalse()

            val ownAtts = recordsService.getAtts(decisionRef(wsADec.id), DECISION_ATTS)
            assertThat(ownAtts["key"].asText()).isEqualTo("Decision_iso_a")
            assertThat(ownAtts["name"].asText()).isNotBlank()
            assertThat(ownAtts["version"].asInt()).isEqualTo(1)
            assertThat(ownAtts["definition?id"].asText()).isEqualTo(
                EntityRef.create(
                    AppName.EPROC,
                    DMN_DEF_RECORDS_SOURCE_ID,
                    workspaceService.addWsPrefixToId("ws-iso-a", WS_A)
                ).toString()
            )

            // Direct ID read on foreign workspace, ungranted global, and orphaned decision must be denied
            for (deniedId in listOf(wsBDec.id, globalDec.id, orphanWsADec.id)) {
                val deniedAtts = recordsService.getAtts(decisionRef(deniedId), DECISION_ATTS)
                assertThat(deniedAtts["key"].asText()).describedAs("key for denied $deniedId").isEmpty()
                assertThat(deniedAtts["name"].asText()).describedAs("name for denied $deniedId").isEmpty()
                assertThat(deniedAtts["definition?id"].asText()).describedAs("definition for denied $deniedId").isEmpty()
                assertThat(deniedAtts["version"].asInt(0)).describedAs("version for denied $deniedId").isEqualTo(0)
            }
        }
    }

    @Test
    fun `global workspace decisions enforce section and definition read permissions`() {
        val allowedSection = createDmnSection("sec-allowed-${UUID.randomUUID()}")
        val deniedSection = createDmnSection("sec-denied-${UUID.randomUUID()}")

        val allowedBySection = deployDmn(
            defId = "global-sec-allowed",
            decisionKey = "Decision_global_sec_allowed",
            workspace = "",
            sectionRef = allowedSection
        )
        val deniedBySection = deployDmn(
            defId = "global-sec-denied",
            decisionKey = "Decision_global_sec_denied",
            workspace = "",
            sectionRef = deniedSection
        )
        val allowedDirect = deployDmn(
            defId = "global-direct-allowed",
            decisionKey = "Decision_global_direct_allowed",
            workspace = "",
            sectionRef = deniedSection
        )
        val orphanGlobal = deployOrphanDmn(
            resourceName = "global-orphan$DMN_RESOURCE_NAME_POSTFIX",
            decisionKey = "Decision_global_orphan"
        )

        grants[allowedSection] = CustomRecordPerms(
            listOf(CustomRecordPermsData(setOf("read"), setOf(GROUP_DMN_READERS), emptySet()))
        )
        val directDefRef = EntityRef.create(AppName.EPROC, DMN_DEF_RECORDS_SOURCE_ID, "global-direct-allowed")
        grants[directDefRef] = CustomRecordPerms(
            listOf(CustomRecordPermsData(setOf("read"), setOf(USER_READER), emptySet()))
        )

        AuthContext.runAs(USER_READER, listOf(AuthRole.USER, GROUP_DMN_READERS)) {
            val res = queryDecisions()
            assertThat(res.getRecords()).containsExactlyInAnyOrder(
                decisionRef(allowedBySection.id),
                decisionRef(allowedDirect.id)
            )
            assertThat(res.getTotalCount()).isEqualTo(2)
            assertThat(res.getHasMore()).isFalse()

            assertThat(recordsService.getAtt(decisionRef(allowedBySection.id), "key").asText())
                .isEqualTo("Decision_global_sec_allowed")
            assertThat(recordsService.getAtt(decisionRef(allowedDirect.id), "key").asText())
                .isEqualTo("Decision_global_direct_allowed")
            assertThat(recordsService.getAtt(decisionRef(deniedBySection.id), "key").asText()).isEmpty()
            assertThat(recordsService.getAtt(decisionRef(orphanGlobal.id), "key").asText()).isEmpty()
        }

        AuthContext.runAs(USER_NO_PERMS, listOf(AuthRole.USER, "GROUP_all")) {
            val res = queryDecisions()
            assertThat(res.getRecords()).isEmpty()
            assertThat(res.getTotalCount()).isEqualTo(0)
            assertThat(res.getHasMore()).isFalse()

            for (id in listOf(allowedBySection.id, deniedBySection.id, allowedDirect.id, orphanGlobal.id)) {
                assertThat(recordsService.getAtt(decisionRef(id), "key").asText()).isEmpty()
            }
        }
    }

    @Test
    fun `admin follows DMN permission model and workspace query scoping and fails closed on orphans`() {
        val globalDec = deployDmn(defId = "adm-global", decisionKey = "Decision_adm_global", workspace = "")
        val wsADec = deployDmn(defId = "adm-wsa", decisionKey = "Decision_adm_wsa", workspace = WS_A)
        val wsBDec = deployDmn(defId = "adm-wsb", decisionKey = "Decision_adm_wsb", workspace = WS_B)
        val orphanDec = deployOrphanDmn(resourceName = "adm-orphan$DMN_RESOURCE_NAME_POSTFIX", decisionKey = "Decision_adm_orphan")

        AuthContext.runAs(USER_ADMIN, listOf(AuthRole.ADMIN)) {
            val defaultQuery = queryDecisions()
            assertThat(defaultQuery.getRecords()).containsExactlyInAnyOrder(
                decisionRef(globalDec.id),
                decisionRef(wsADec.id)
            )
            assertThat(defaultQuery.getTotalCount()).isEqualTo(2)

            val wsBQuery = queryDecisions(workspaces = listOf(WS_B))
            assertThat(wsBQuery.getRecords()).isEmpty()
            assertThat(wsBQuery.getTotalCount()).isEqualTo(0)

            assertThat(recordsService.getAtt(decisionRef(globalDec.id), "key").asText())
                .isEqualTo("Decision_adm_global")
            assertThat(recordsService.getAtt(decisionRef(wsADec.id), "key").asText())
                .isEqualTo("Decision_adm_wsa")
            // Orphaned decision has no backing dmn-def -> fail-closed for non-system callers
            assertThat(recordsService.getAtt(decisionRef(orphanDec.id), "key").asText()).isEmpty()
        }
    }

    @Test
    fun `mixed batch getRecordsAtts preserves input order and handles empty input safely`() {
        val wsADec = deployDmn(defId = "batch-wsa", decisionKey = "Decision_batch_wsa", workspace = WS_A)
        val wsBDec = deployDmn(defId = "batch-wsb", decisionKey = "Decision_batch_wsb", workspace = WS_B)
        val orphanDec = deployOrphanDmn(resourceName = "batch-orphan$DMN_RESOURCE_NAME_POSTFIX", decisionKey = "Decision_batch_orphan")

        AuthContext.runAs(USER_WS_A, listOf(AuthRole.USER, "GROUP_all")) {
            assertThat(dmnDecisionRecords.getRecordsAtts(emptyList())).isEmpty()

            val refs = listOf(
                decisionRef(wsBDec.id),
                decisionRef(wsADec.id),
                decisionRef("missing-decision:1:0000"),
                decisionRef(orphanDec.id),
                decisionRef(wsADec.id)
            )

            val batch = recordsService.getAtts(refs, DECISION_ATTS)
            assertThat(batch).hasSize(5)

            // index 0: denied foreign workspace
            assertThat(batch[0]["key"].asText()).isEmpty()
            assertThat(batch[0]["definition?id"].asText()).isEmpty()
            assertThat(batch[0]["version"].asInt(0)).isEqualTo(0)

            // index 1: allowed ws-a
            assertThat(batch[1]["key"].asText()).isEqualTo("Decision_batch_wsa")
            assertThat(batch[1]["version"].asInt()).isEqualTo(1)
            assertThat(batch[1]["definition?id"].asText()).isNotBlank()

            // index 2: missing ID
            assertThat(batch[2]["key"].asText()).isEmpty()
            assertThat(batch[2]["definition?id"].asText()).isEmpty()
            assertThat(batch[2]["version"].asInt(0)).isEqualTo(0)

            // index 3: orphaned decision
            assertThat(batch[3]["key"].asText()).isEmpty()
            assertThat(batch[3]["definition?id"].asText()).isEmpty()
            assertThat(batch[3]["version"].asInt(0)).isEqualTo(0)

            // index 4: duplicate allowed ws-a
            assertThat(batch[4]["key"].asText()).isEqualTo("Decision_batch_wsa")
            assertThat(batch[4]["version"].asInt()).isEqualTo(1)
        }
    }

    @Test
    fun `pagination reflects only authorized records when unauthorized definitions are interspersed`() {
        val allowedRefs = ArrayList<EntityRef>()
        for (i in 0 until 10) {
            val isAllowed = i % 2 == 0
            val ws = if (isAllowed) WS_A else WS_B
            val dec = deployDmn(
                defId = "page-def-$i",
                decisionKey = "Decision_page_${i.toString().padStart(2, '0')}",
                workspace = ws
            )
            if (isAllowed) {
                allowedRefs.add(decisionRef(dec.id))
            }
        }

        AuthContext.runAs(USER_WS_A, listOf(AuthRole.USER, "GROUP_all")) {
            val page0 = queryDecisions(skipCount = 0, maxItems = 2)
            assertThat(page0.getRecords()).hasSize(2)
            assertThat(page0.getTotalCount()).isEqualTo(5)
            assertThat(page0.getHasMore()).isTrue()

            val page1 = queryDecisions(skipCount = 2, maxItems = 2)
            assertThat(page1.getRecords()).hasSize(2)
            assertThat(page1.getTotalCount()).isEqualTo(5)
            assertThat(page1.getHasMore()).isTrue()

            val page2 = queryDecisions(skipCount = 4, maxItems = 2)
            assertThat(page2.getRecords()).hasSize(1)
            assertThat(page2.getTotalCount()).isEqualTo(5)
            assertThat(page2.getHasMore()).isFalse()

            val allPaged = page0.getRecords() + page1.getRecords() + page2.getRecords()
            assertThat(allPaged).containsExactlyElementsOf(allowedRefs)

            val countOnly = queryDecisions(skipCount = 0, maxItems = 0)
            assertThat(countOnly.getRecords()).isEmpty()
            assertThat(countOnly.getTotalCount()).isEqualTo(5)
            assertThat(countOnly.getHasMore()).isTrue()

            val unlimited = queryDecisions(skipCount = 1, maxItems = -1)
            assertThat(unlimited.getRecords()).containsExactlyElementsOf(allowedRefs.drop(1))
            assertThat(unlimited.getTotalCount()).isEqualTo(5)
            assertThat(unlimited.getHasMore()).isFalse()
        }
    }

    @Test
    fun `multiple historical versions of same DMN definitions are all returned in deterministic order`() {
        val aV1 = deployDmn(defId = "hist-def-a", decisionKey = "Decision_hist_a", workspace = WS_A, versionLabel = "v1")
        val aV2 = deployDmn(defId = "hist-def-a", decisionKey = "Decision_hist_a", workspace = WS_A, versionLabel = "v2")
        val aV3 = deployDmn(defId = "hist-def-a", decisionKey = "Decision_hist_a", workspace = WS_A, versionLabel = "v3")
        val bV1 = deployDmn(defId = "hist-def-b", decisionKey = "Decision_hist_b", workspace = WS_A, versionLabel = "v1")
        val bV2 = deployDmn(defId = "hist-def-b", decisionKey = "Decision_hist_b", workspace = WS_A, versionLabel = "v2")
        val deniedV1 = deployDmn(defId = "hist-def-wsb", decisionKey = "Decision_hist_c", workspace = WS_B, versionLabel = "v1")
        val deniedV2 = deployDmn(defId = "hist-def-wsb", decisionKey = "Decision_hist_c", workspace = WS_B, versionLabel = "v2")

        assertThat(listOf(aV1.version, aV2.version, aV3.version)).containsExactly(1, 2, 3)
        assertThat(listOf(bV1.version, bV2.version)).containsExactly(1, 2)
        assertThat(listOf(deniedV1.version, deniedV2.version)).containsExactly(1, 2)

        val expectedWsARefs = listOf(aV1, aV2, aV3, bV1, bV2).map { decisionRef(it.id) }
        val expectedAllRefs = listOf(aV1, aV2, aV3, bV1, bV2, deniedV1, deniedV2).map { decisionRef(it.id) }

        AuthContext.runAs(USER_WS_A, listOf(AuthRole.USER, "GROUP_all")) {
            val allRes = queryDecisions()
            assertThat(allRes.getRecords()).containsExactlyElementsOf(expectedWsARefs)
            assertThat(allRes.getTotalCount()).isEqualTo(5)
            assertThat(allRes.getHasMore()).isFalse()

            val page1 = queryDecisions(skipCount = 1, maxItems = 2)
            assertThat(page1.getRecords()).containsExactly(decisionRef(aV2.id), decisionRef(aV3.id))
            assertThat(page1.getTotalCount()).isEqualTo(5)
            assertThat(page1.getHasMore()).isTrue()

            val page2 = queryDecisions(skipCount = 3, maxItems = 2)
            assertThat(page2.getRecords()).containsExactly(decisionRef(bV1.id), decisionRef(bV2.id))
            assertThat(page2.getTotalCount()).isEqualTo(5)
            assertThat(page2.getHasMore()).isFalse()

            val countOnly = queryDecisions(skipCount = 0, maxItems = 0)
            assertThat(countOnly.getRecords()).isEmpty()
            assertThat(countOnly.getTotalCount()).isEqualTo(5)
            assertThat(countOnly.getHasMore()).isTrue()

            val unlimited = queryDecisions(skipCount = 2, maxItems = -1)
            assertThat(unlimited.getRecords()).containsExactlyElementsOf(expectedWsARefs.drop(2))
            assertThat(unlimited.getTotalCount()).isEqualTo(5)
            assertThat(unlimited.getHasMore()).isFalse()
        }

        AuthContext.runAsSystem {
            val sysAll = queryDecisions()
            assertThat(sysAll.getRecords()).containsExactlyElementsOf(expectedAllRefs)
            assertThat(sysAll.getTotalCount()).isEqualTo(7)
            assertThat(sysAll.getHasMore()).isFalse()

            val sysWsA = queryDecisions(workspaces = listOf(WS_A), skipCount = 1, maxItems = 3)
            assertThat(sysWsA.getRecords()).containsExactly(
                decisionRef(aV2.id),
                decisionRef(aV3.id),
                decisionRef(bV1.id)
            )
            assertThat(sysWsA.getTotalCount()).isEqualTo(5)
            assertThat(sysWsA.getHasMore()).isTrue()

            val sysUnlimited = queryDecisions(workspaces = listOf(WS_A), skipCount = 2, maxItems = -1)
            assertThat(sysUnlimited.getRecords()).containsExactlyElementsOf(expectedWsARefs.drop(2))
            assertThat(sysUnlimited.getTotalCount()).isEqualTo(5)
            assertThat(sysUnlimited.getHasMore()).isFalse()
        }
    }

    @Test
    fun `pagination crosses permission batch boundaries and works across IN and streaming fallback`() {
        val allowedDecisions = ArrayList<DecisionDefinition>()
        for (i in 0 until 5) {
            val key = "Decision_batch_${i.toString().padStart(2, '0')}"
            val defId = "batch-allowed-$i"
            allowedDecisions.add(deployDmn(defId = defId, decisionKey = key, workspace = WS_A, versionLabel = "v1"))
            if (i < 2) {
                allowedDecisions.add(deployDmn(defId = defId, decisionKey = key, workspace = WS_A, versionLabel = "v2"))
            }
        }
        // 3 denied global definitions (included in USER_WS_A's SQL workspace scope because global "" is in scope)
        for (i in 0 until 3) {
            deployDmn(
                defId = "batch-denied-global-$i",
                decisionKey = "Decision_batch_denied_$i",
                workspace = ""
            )
        }
        val expectedRefs = allowedDecisions
            .sortedWith(compareBy<DecisionDefinition> { it.key }.thenBy { it.version }.thenBy { it.id })
            .map { decisionRef(it.id) }
        assertThat(expectedRefs).hasSize(7)

        val origBatchSize = dmnDecisionRecords.resourcePermissionBatchSize
        val origInClauseLimit = dmnDecisionRecords.inClauseLimit
        val origFallbackPageSize = dmnDecisionRecords.fallbackPageSize
        try {
            dmnDecisionRecords.resourcePermissionBatchSize = 2

            AuthContext.runAs(USER_WS_A, listOf(AuthRole.USER, "GROUP_all")) {
                // 1) SQL IN allowlist path (authorized = 5 <= 500)
                dmnDecisionRecords.inClauseLimit = 500
                assertPagedSequenceMatches(expectedRefs, pageSize = 3)

                // 2) Streaming (ID_, RESOURCE_NAME_) allowlist fallback path (authorized = 5 > 2)
                dmnDecisionRecords.inClauseLimit = 2
                dmnDecisionRecords.fallbackPageSize = 2
                assertPagedSequenceMatches(expectedRefs, pageSize = 3)

                val unlimitedFallback = queryDecisions(skipCount = 2, maxItems = -1)
                assertThat(unlimitedFallback.getRecords()).containsExactlyElementsOf(expectedRefs.drop(2))
                assertThat(unlimitedFallback.getTotalCount()).isEqualTo(7)
                assertThat(unlimitedFallback.getHasMore()).isFalse()

                val outOfRange = queryDecisions(skipCount = 7, maxItems = 2)
                assertThat(outOfRange.getRecords()).isEmpty()
                assertThat(outOfRange.getTotalCount()).isEqualTo(7)
                assertThat(outOfRange.getHasMore()).isFalse()
            }
        } finally {
            dmnDecisionRecords.resourcePermissionBatchSize = origBatchSize
            dmnDecisionRecords.inClauseLimit = origInClauseLimit
            dmnDecisionRecords.fallbackPageSize = origFallbackPageSize
        }
    }

    @Test
    fun `concurrent deployment of unauthorized DMN between permission scan and page fetch is never returned`() {
        val authorizedDecisions = (0 until 3).map { i ->
            deployDmn(
                defId = "toctou-allowed-$i",
                decisionKey = "Decision_toctou_10_allowed_$i",
                workspace = WS_A
            )
        }
        val expectedRefs = authorizedDecisions.map { decisionRef(it.id) }
        val wsASysId = workspaceService.getWorkspaceSystemId(WS_A)

        val mockRepoService = mock(RepositoryService::class.java)
        val spyMyBatis = spy(camundaMyBatisExtension)
        var onAfterResourceScan: (() -> Unit)? = null

        doAnswer { invocation ->
            val result = invocation.callRealMethod()
            val hook = onAfterResourceScan
            if (hook != null) {
                onAfterResourceScan = null
                hook.invoke()
            }
            result
        }.`when`(spyMyBatis).getDmnDecisionResourceCountsByWsSysId(any(), any(), any())

        val isolatedDao = DmnDecisionRecords(mockRepoService, spyMyBatis, workspaceService).apply {
            setRecordsServiceFactory(recordsServiceFactory)
        }

        fun runDirectQuery(skipCount: Int = 0, maxItems: Int = 10): RecsQueryRes<EntityRef> {
            val query = RecordsQuery.create {
                withSourceId(DmnDecisionRecords.ID)
                withWorkspaces(listOf(WS_A))
                withPage(QueryPage(maxItems, skipCount, null))
            }
            return isolatedDao.queryRecords(query)
        }

        // 1) IN allowlist branch (authorized = 3 <= 500, zero denied resources existed during scan)
        var intruderIn: DecisionDefinition? = null
        onAfterResourceScan = {
            intruderIn = deployOrphanDmn(
                resourceName = "$wsASysId..toctou-intruder-in$DMN_RESOURCE_NAME_POSTFIX",
                decisionKey = "Decision_toctou_00_intruder_in"
            )
        }

        AuthContext.runAs(USER_WS_A, listOf(AuthRole.USER, "GROUP_all")) {
            isolatedDao.inClauseLimit = 500
            val inRes = runDirectQuery(skipCount = 0, maxItems = 2)
            assertThat(intruderIn).isNotNull()
            assertThat(
                camundaRepositoryService.createDecisionDefinitionQuery()
                    .decisionDefinitionId(intruderIn!!.id)
                    .singleResult()
            ).isNotNull()

            assertThat(inRes.getRecords()).containsExactly(expectedRefs[0], expectedRefs[1])
            assertThat(inRes.getRecords()).doesNotContain(decisionRef(intruderIn!!.id))
            assertThat(inRes.getTotalCount()).isEqualTo(3)
            assertThat(inRes.getHasMore()).isTrue()

            val inFullRes = runDirectQuery(skipCount = 0, maxItems = 10)
            assertThat(inFullRes.getRecords()).containsExactlyElementsOf(expectedRefs)
            assertThat(inFullRes.getRecords()).doesNotContain(decisionRef(intruderIn!!.id))
            assertThat(inFullRes.getTotalCount()).isEqualTo(3)
            assertThat(inFullRes.getHasMore()).isFalse()
        }

        // 2) Streaming fallback allowlist branch (authorized = 3 > inClauseLimit = 1)
        var intruderFallback: DecisionDefinition? = null
        onAfterResourceScan = {
            intruderFallback = deployOrphanDmn(
                resourceName = "$wsASysId..toctou-intruder-fb$DMN_RESOURCE_NAME_POSTFIX",
                decisionKey = "Decision_toctou_00_intruder_fb"
            )
        }

        AuthContext.runAs(USER_WS_A, listOf(AuthRole.USER, "GROUP_all")) {
            isolatedDao.inClauseLimit = 1
            isolatedDao.fallbackPageSize = 2
            val fbRes = runDirectQuery(skipCount = 0, maxItems = 2)
            assertThat(intruderFallback).isNotNull()
            assertThat(
                camundaRepositoryService.createDecisionDefinitionQuery()
                    .decisionDefinitionId(intruderFallback!!.id)
                    .singleResult()
            ).isNotNull()

            assertThat(fbRes.getRecords()).containsExactly(expectedRefs[0], expectedRefs[1])
            assertThat(fbRes.getRecords()).doesNotContain(
                decisionRef(intruderIn!!.id),
                decisionRef(intruderFallback!!.id)
            )
            assertThat(fbRes.getTotalCount()).isEqualTo(3)
            assertThat(fbRes.getHasMore()).isTrue()

            val fbFullRes = runDirectQuery(skipCount = 0, maxItems = 10)
            assertThat(fbFullRes.getRecords()).containsExactlyElementsOf(expectedRefs)
            assertThat(fbFullRes.getRecords()).doesNotContain(
                decisionRef(intruderIn!!.id),
                decisionRef(intruderFallback!!.id)
            )
            assertThat(fbFullRes.getTotalCount()).isEqualTo(3)
            assertThat(fbFullRes.getHasMore()).isFalse()
        }

        verifyNoInteractions(mockRepoService)
    }

    @Test
    fun `queryRecords never calls Camunda unlimitedList and skips ID query on count-only and stops early on fallback`() {
        val allowedDecisions = ArrayList<DecisionDefinition>()
        for (i in 0 until 6) {
            allowedDecisions.add(
                deployDmn(
                    defId = "bounded-wsa-$i",
                    decisionKey = "Decision_bounded_a_${i.toString().padStart(2, '0')}",
                    workspace = WS_A
                )
            )
        }
        for (i in 0 until 3) {
            deployDmn(
                defId = "bounded-global-$i",
                decisionKey = "Decision_bounded_g_${i.toString().padStart(2, '0')}",
                workspace = ""
            )
        }

        val mockRepoService = mock(RepositoryService::class.java)
        val spyMyBatis = spy(camundaMyBatisExtension)
        val isolatedDao = DmnDecisionRecords(mockRepoService, spyMyBatis, workspaceService).apply {
            setRecordsServiceFactory(recordsServiceFactory)
        }

        fun runDirectQuery(workspaces: List<String> = emptyList(), skipCount: Int = 0, maxItems: Int = 100): RecsQueryRes<EntityRef> {
            val query = RecordsQuery.create {
                withSourceId(DmnDecisionRecords.ID)
                withWorkspaces(workspaces)
                withPage(QueryPage(maxItems, skipCount, null))
            }
            return isolatedDao.queryRecords(query)
        }

        // System count-only & paged & unlimited never touch RepositoryService and count-only skips ID select
        AuthContext.runAsSystem {
            val sysCountOnly = runDirectQuery(maxItems = 0)
            assertThat(sysCountOnly.getRecords()).isEmpty()
            assertThat(sysCountOnly.getTotalCount()).isEqualTo(9)
            assertThat(sysCountOnly.getHasMore()).isTrue()
            verify(spyMyBatis, never()).getDmnDecisionIdsByWsSysId(any(), any(), any(), any())

            val sysWsCountOnly = runDirectQuery(workspaces = listOf(WS_A), maxItems = 0)
            assertThat(sysWsCountOnly.getRecords()).isEmpty()
            assertThat(sysWsCountOnly.getTotalCount()).isEqualTo(6)
            assertThat(sysWsCountOnly.getHasMore()).isTrue()
            verify(spyMyBatis, never()).getDmnDecisionIdsByWsSysId(any(), any(), any(), any())

            val sysUnlimited = runDirectQuery(workspaces = listOf(WS_A), skipCount = 1, maxItems = -1)
            assertThat(sysUnlimited.getRecords()).hasSize(5)
            assertThat(sysUnlimited.getTotalCount()).isEqualTo(6)
            assertThat(sysUnlimited.getHasMore()).isFalse()
        }

        // Non-system count-only skips version ID select completely
        reset(spyMyBatis)
        AuthContext.runAs(USER_WS_A, listOf(AuthRole.USER, "GROUP_all")) {
            val countOnly = runDirectQuery(maxItems = 0)
            assertThat(countOnly.getRecords()).isEmpty()
            assertThat(countOnly.getTotalCount()).isEqualTo(6)
            assertThat(countOnly.getHasMore()).isTrue()
            verify(spyMyBatis, never()).getDmnDecisionIdsByWsSysId(any(), any(), any(), any())
            verify(spyMyBatis, never()).getDmnDecisionIdAndResourcesByWsSysId(any(), any(), any())

            val outOfRange = runDirectQuery(skipCount = 6, maxItems = 5)
            assertThat(outOfRange.getRecords()).isEmpty()
            assertThat(outOfRange.getTotalCount()).isEqualTo(6)
            assertThat(outOfRange.getHasMore()).isFalse()
            verify(spyMyBatis, never()).getDmnDecisionIdsByWsSysId(any(), any(), any(), any())
            verify(spyMyBatis, never()).getDmnDecisionIdAndResourcesByWsSysId(any(), any(), any())

            // Streaming fallback early-stop: 9 total rows, page size 2 -> asking for 1 item stops on page 1
            isolatedDao.inClauseLimit = 1
            isolatedDao.fallbackPageSize = 2
            val firstOnly = runDirectQuery(skipCount = 0, maxItems = 1)
            assertThat(firstOnly.getRecords()).containsExactly(decisionRef(allowedDecisions[0].id))
            assertThat(firstOnly.getTotalCount()).isEqualTo(6)
            assertThat(firstOnly.getHasMore()).isTrue()
            verify(spyMyBatis, atMost(1)).getDmnDecisionIdAndResourcesByWsSysId(any(), any(), any())
        }

        // RepositoryService.createDecisionDefinitionQuery() / unlimitedList() was NEVER called
        verifyNoInteractions(mockRepoService)
    }

    @Test
    fun `malformed resourceName without dmn suffix and unknown wsSysId fail closed without global fallback`() {
        val unknownWsSysId = "unknown-ws-${UUID.randomUUID()}-sys-id"
        workspaceApi.addUnknownSysId(unknownWsSysId)
        assertThat(workspaceService.getWorkspaceIdBySystemId(unknownWsSysId)).isEmpty()

        val wsASysId = workspaceService.getWorkspaceSystemId(WS_A)

        // Create readable backing dmn-def records that forged Camunda resourceNames could try to hijack
        val shadowGlobalDefId = "$unknownWsSysId:shadow-def"
        val shadowGlobalDefRef = saveDmnDefWithoutDeploy(defId = shadowGlobalDefId, workspace = "")
        val malformedGlobalDefId = "malformed-global.dmn11.xml"
        val malformedGlobalDefRef = saveDmnDefWithoutDeploy(defId = malformedGlobalDefId, workspace = "")
        saveDmnDefWithoutDeploy(defId = "malformed-wsa.dmn11.xml", workspace = WS_A)
        saveDmnDefWithoutDeploy(defId = "colon-target", workspace = WS_A)

        grants[shadowGlobalDefRef] = CustomRecordPerms(
            listOf(CustomRecordPermsData(setOf("read"), setOf(USER_READER, USER_WS_A), emptySet()))
        )
        grants[malformedGlobalDefRef] = CustomRecordPerms(
            listOf(CustomRecordPermsData(setOf("read"), setOf(USER_READER, USER_WS_A), emptySet()))
        )

        // Confirm the shadow backing dmn-def records really exist and are readable by USER_READER
        AuthContext.runAs(USER_READER, listOf(AuthRole.USER, "GROUP_all")) {
            assertThat(recordsService.getAtt(shadowGlobalDefRef, "permissions._has.read?bool!").asBoolean()).isTrue()
            assertThat(recordsService.getAtt(malformedGlobalDefRef, "permissions._has.read?bool!").asBoolean()).isTrue()
        }

        // Deploy malformed / unknown-sysId Camunda DMN definitions directly (Camunda parses .dmn and .dmn11.xml)
        val noDmnSuffixGlobal = deployOrphanDmn(
            resourceName = malformedGlobalDefId,
            decisionKey = "Decision_malformed_global"
        )
        val noDmnSuffixWsA = deployOrphanDmn(
            resourceName = "$wsASysId..malformed-wsa.dmn11.xml",
            decisionKey = "Decision_malformed_wsa"
        )
        val unknownWsDec = deployOrphanDmn(
            resourceName = "$unknownWsSysId..shadow-def.dmn",
            decisionKey = "Decision_unknown_ws"
        )
        val dollarWsDec = deployOrphanDmn(
            resourceName = "bad\$ws..dollar-def.dmn",
            decisionKey = "Decision_dollar_ws"
        )
        val colonInGlobalDec = deployOrphanDmn(
            resourceName = "$wsASysId:colon-target.dmn",
            decisionKey = "Decision_colon_global"
        )

        val forgedDecisions = listOf(
            noDmnSuffixGlobal,
            noDmnSuffixWsA,
            unknownWsDec,
            dollarWsDec,
            colonInGlobalDec
        )
        val forgedRefs = forgedDecisions.map { decisionRef(it.id) }

        for ((user, roles) in listOf(
            USER_READER to listOf(AuthRole.USER, "GROUP_all"),
            USER_WS_A to listOf(AuthRole.USER, "GROUP_all"),
            USER_ADMIN to listOf(AuthRole.ADMIN)
        )) {
            AuthContext.runAs(user, roles) {
                val res = queryDecisions()
                assertThat(res.getRecords()).doesNotContainAnyElementsOf(forgedRefs)
                assertThat(res.getTotalCount()).isEqualTo(0)

                for (forged in forgedDecisions) {
                    val atts = recordsService.getAtts(decisionRef(forged.id), DECISION_ATTS)
                    assertThat(atts["key"].asText())
                        .describedAs("user=$user key for forged ${forged.resourceName}")
                        .isEmpty()
                    assertThat(atts["definition?id"].asText())
                        .describedAs("user=$user definition for forged ${forged.resourceName}")
                        .isEmpty()
                    assertThat(atts["version"].asInt(0))
                        .describedAs("user=$user version for forged ${forged.resourceName}")
                        .isEqualTo(0)
                }
            }
        }

        // System caller still sees all definitions unfiltered and can inspect their metadata
        AuthContext.runAsSystem {
            val sysAll = queryDecisions()
            assertThat(sysAll.getRecords()).containsAll(forgedRefs)
            assertThat(sysAll.getTotalCount()).isEqualTo(forgedDecisions.size.toLong())

            val unknownWsAtts = recordsService.getAtts(decisionRef(unknownWsDec.id), DECISION_ATTS)
            assertThat(unknownWsAtts["key"].asText()).isEqualTo("Decision_unknown_ws")
            assertThat(unknownWsAtts["version"].asInt()).isEqualTo(1)
            assertThat(unknownWsAtts["definition?id"].asText()).isEmpty()
        }
    }

    @Test
    fun `workspace SQL LIKE escaping prevents underscore wildcard cross-workspace leak`() {
        val wsUnder = "dmn_like_a"
        val wsOther = "dmnXlikeXa"
        val userUnder = "dmnUserLikeUnder"
        workspaceApi.setUserWorkspaces(userUnder, setOf(wsUnder))

        val underDec = deployDmn(defId = "like-under", decisionKey = "Decision_like_under", workspace = wsUnder)
        deployDmn(defId = "like-other", decisionKey = "Decision_like_other", workspace = wsOther)

        AuthContext.runAs(userUnder, listOf(AuthRole.USER, "GROUP_all")) {
            val res = queryDecisions()
            assertThat(res.getRecords()).containsExactly(decisionRef(underDec.id))
            assertThat(res.getTotalCount()).isEqualTo(1)
        }

        AuthContext.runAsSystem {
            val sysRes = queryDecisions(workspaces = listOf(wsUnder))
            assertThat(sysRes.getRecords()).containsExactly(decisionRef(underDec.id))
            assertThat(sysRes.getTotalCount()).isEqualTo(1)
        }
    }

    private fun assertPagedSequenceMatches(expectedRefs: List<EntityRef>, pageSize: Int) {
        val collected = ArrayList<EntityRef>()
        var skip = 0
        while (skip < expectedRefs.size) {
            val page = queryDecisions(skipCount = skip, maxItems = pageSize)
            assertThat(page.getTotalCount()).isEqualTo(expectedRefs.size.toLong())
            assertThat(page.getHasMore()).isEqualTo(skip + pageSize < expectedRefs.size)
            collected.addAll(page.getRecords())
            skip += pageSize
        }
        assertThat(collected).containsExactlyElementsOf(expectedRefs)
    }

    private fun queryDecisions(
        workspaces: List<String> = emptyList(),
        skipCount: Int = 0,
        maxItems: Int = 100
    ): RecsQueryRes<EntityRef> {
        val query = RecordsQuery.create {
            withSourceId(DmnDecisionRecords.ID)
            withWorkspaces(workspaces)
            withPage(QueryPage(maxItems, skipCount, null))
        }
        return recordsService.query(query)
    }

    private fun createDmnSection(id: String): EntityRef {
        return AuthContext.runAsSystem {
            recordsService.create("${SectionType.DMN.sourceId}-repo", mapOf("id" to id, "name" to MLText(id)))
            createdSections.add(EntityRef.create(AppName.EPROC, "${SectionType.DMN.sourceId}-repo", id))
            SectionType.DMN.getRef(id)
        }
    }

    private fun deployDmn(
        defId: String,
        decisionKey: String,
        workspace: String,
        sectionRef: EntityRef = SectionType.DMN.getRef("DEFAULT"),
        versionLabel: String = ""
    ): DecisionDefinition {
        val nameSuffix = if (versionLabel.isNotBlank()) " $versionLabel" else ""
        val xml = baseDmnXml
            .replace("ecos:defId=\"simple-dmn-test\"", "ecos:defId=\"$defId\"")
            .replace("id=\"simple-dmn-test\"", "id=\"$defId\"")
            .replace("name=\"simple-dmn-test\"", "name=\"$defId$nameSuffix\"")
            .replace("Decision_simple-dmn", decisionKey)
            .replace("eproc/dmn-section@DEFAULT", sectionRef.toString())

        return AuthContext.runAsSystem {
            val recordAtts = RecordAtts(EntityRef.create(AppName.EPROC, DMN_DEF_RECORDS_SOURCE_ID, "")).apply {
                this["defId"] = defId
                this["definition"] = xml
                this["sectionRef"] = sectionRef
                this["action"] = DmnDefActions.DEPLOY.toString()
                if (workspace.isNotBlank()) {
                    this[RecordConstants.ATT_WORKSPACE] = workspace
                }
            }
            recordsService.mutate(recordAtts)
            camundaRepositoryService.createDecisionDefinitionQuery()
                .decisionDefinitionKey(decisionKey)
                .latestVersion()
                .singleResult()
        }
    }

    private fun saveDmnDefWithoutDeploy(
        defId: String,
        workspace: String,
        sectionRef: EntityRef = SectionType.DMN.getRef("DEFAULT")
    ): EntityRef {
        return AuthContext.runAsSystem {
            procDefService.uploadProcDef(
                NewProcessDefDto(
                    id = defId,
                    name = MLText(defId),
                    procType = DMN_PROC_TYPE,
                    workspace = workspace,
                    format = DMN_FORMAT,
                    data = baseDmnXml.toByteArray(),
                    image = null,
                    sectionRef = sectionRef
                )
            )
            val localId = workspaceService.addWsPrefixToId(defId, workspace)
            EntityRef.create(AppName.EPROC, DMN_DEF_RECORDS_SOURCE_ID, localId)
        }
    }

    private fun deployOrphanDmn(resourceName: String, decisionKey: String): DecisionDefinition {
        val xml = baseDmnXml
            .replace("Decision_simple-dmn", decisionKey)
        return AuthContext.runAsSystem {
            val deployment = camundaRepositoryService.createDeployment()
                .addInputStream(resourceName, xml.byteInputStream())
                .name("Orphan $decisionKey")
                .deployWithResult()
            camundaRepositoryService.createDecisionDefinitionQuery()
                .deploymentId(deployment.id)
                .singleResult()
        }
    }

    private fun decisionRef(decisionId: String): EntityRef {
        return EntityRef.create(AppName.EPROC, DmnDecisionRecords.ID, decisionId)
    }
}
