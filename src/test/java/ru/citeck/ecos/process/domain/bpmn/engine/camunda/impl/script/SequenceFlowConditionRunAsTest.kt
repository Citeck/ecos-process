package ru.citeck.ecos.process.domain.bpmn.engine.camunda.impl.script

import org.assertj.core.api.Assertions.assertThat
import org.camunda.bpm.engine.HistoryService
import org.camunda.bpm.engine.RuntimeService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import ru.citeck.ecos.commons.utils.resource.ResourceUtils
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthUser
import ru.citeck.ecos.model.lib.workspace.WorkspaceService
import ru.citeck.ecos.process.EprocApp
import ru.citeck.ecos.process.domain.BpmnProcHelper
import ru.citeck.ecos.process.domain.bpmn.engine.camunda.BPMN_DOCUMENT_REF
import ru.citeck.ecos.process.domain.bpmn.process.BpmnProcessService
import ru.citeck.ecos.process.domain.bpmn.process.StartProcessRequest
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.dao.AbstractRecordsDao
import ru.citeck.ecos.records3.record.dao.atts.RecordAttsDao
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.lib.spring.test.extension.EcosSpringExtension
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies that BPMN sequence-flow conditions (both top-level and inside nested subprocesses)
 * evaluate under the workspace-system user for a workspace process and under [AuthUser.SYSTEM]
 * for a global process, rather than inheriting the calling user's [AuthContext].
 */
@ExtendWith(EcosSpringExtension::class)
@SpringBootTest(classes = [EprocApp::class])
class SequenceFlowConditionRunAsTest {

    companion object {
        private const val PROC_ID = "test-gateway-condition-run-as"
        private const val WORKSPACE = "cond-run-as-ws"
        private const val PROBE_SOURCE_ID = "cond-run-as-probe"
        private const val CALLER = "ivan"
    }

    @Autowired
    private lateinit var helper: BpmnProcHelper

    @Autowired
    private lateinit var recordsService: RecordsService

    @Autowired
    private lateinit var workspaceService: WorkspaceService

    @Autowired
    private lateinit var bpmnProcessService: BpmnProcessService

    @Autowired
    private lateinit var runtimeService: RuntimeService

    @Autowired
    private lateinit var historyService: HistoryService

    private val probe = ProbeRecordsDao()

    @BeforeEach
    fun setUp() {
        probe.reads.clear()
        recordsService.register(probe)
    }

    @AfterEach
    fun tearDown() {
        recordsService.unregister(PROBE_SOURCE_ID)
        helper.cleanDefinitions()
        helper.cleanDeployments()
    }

    @Test
    fun `sequence flow conditions of a workspace process run as the workspace system user`() {
        val processId = runProcess(WORKSPACE)

        val wsSystemUser = "ws_system_" + workspaceService.getWorkspaceSystemId(WORKSPACE)
        assertThat(probe.reads).containsExactly(
            "topProbe" to wsSystemUser,
            "subProbe" to wsSystemUser
        )
        assertEndedAt(processId, "end_sub_ok", "end_ok")
    }

    @Test
    fun `sequence flow conditions of a global process run as system`() {
        val processId = runProcess("")

        assertThat(probe.reads).containsExactly(
            "topProbe" to AuthUser.SYSTEM,
            "subProbe" to AuthUser.SYSTEM
        )
        assertEndedAt(processId, "end_sub_ok", "end_ok")
    }

    private fun runProcess(workspace: String): String {
        val definition = ResourceUtils.getFile("classpath:test/bpmn/elements/gateway/$PROC_ID.bpmn.xml").readText()
        helper.saveAndDeployBpmnFromString(definition, PROC_ID, workspace)

        val documentRef = EntityRef.create(PROBE_SOURCE_ID, "doc")
        val process = AuthContext.runAs(CALLER) {
            bpmnProcessService.startProcess(
                StartProcessRequest(
                    workspace = workspace,
                    processId = PROC_ID,
                    businessKey = documentRef.toString(),
                    variables = mapOf(BPMN_DOCUMENT_REF to documentRef.toString())
                )
            )
        }

        assertThat(runtimeService.createProcessInstanceQuery().processInstanceId(process.id).count())
            .describedAs("process must run to the end")
            .isZero()
        return process.id
    }

    private fun assertEndedAt(processId: String, vararg expectedActivityIds: String) {
        val completedIds = historyService.createHistoricActivityInstanceQuery()
            .processInstanceId(processId)
            .list()
            .map { it.activityId }
        assertThat(completedIds).contains(*expectedActivityIds)
        assertThat(completedIds).doesNotContain("end_top_fallback", "end_sub_fallback")
    }

    private class ProbeRecordsDao :
        AbstractRecordsDao(),
        RecordAttsDao {

        val reads = CopyOnWriteArrayList<Pair<String, String>>()

        override fun getId() = PROBE_SOURCE_ID

        override fun getRecordAtts(recordId: String): Any = ProbeRecord()

        inner class ProbeRecord {
            fun getTopProbe(): String {
                val runAs = AuthContext.getCurrentRunAsUser()
                reads.add("topProbe" to runAs)
                return if (runAs == AuthUser.SYSTEM || runAs.startsWith("ws_system_")) "allowed" else ""
            }

            fun getSubProbe(): String {
                val runAs = AuthContext.getCurrentRunAsUser()
                reads.add("subProbe" to runAs)
                return if (runAs == AuthUser.SYSTEM || runAs.startsWith("ws_system_")) "allowed" else ""
            }
        }
    }
}
