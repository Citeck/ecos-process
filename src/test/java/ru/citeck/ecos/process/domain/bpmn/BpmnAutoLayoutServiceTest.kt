package ru.citeck.ecos.process.domain.bpmn

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import ru.citeck.ecos.process.EprocApp
import ru.citeck.ecos.process.domain.bpmn.io.BpmnAutoLayoutRequest
import ru.citeck.ecos.process.domain.bpmn.io.BpmnAutoLayoutService
import ru.citeck.ecos.process.domain.bpmn.io.xml.BpmnXmlUtils
import ru.citeck.ecos.webapp.lib.spring.test.extension.EcosSpringExtension
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest(classes = [EprocApp::class])
@ExtendWith(EcosSpringExtension::class)
class BpmnAutoLayoutServiceTest {

    @Autowired
    lateinit var bpmnAutoLayoutService: BpmnAutoLayoutService

    @Test
    fun `test service initialization`() {
        val isReady = bpmnAutoLayoutService.isReady()

        assertTrue(isReady, "BpmnAutoLayoutService should be initialized and ready")
    }

    @Test
    fun `test apply auto-layout to simple BPMN`() {
        val simpleBpmn = """
            <?xml version="1.0" encoding="UTF-8"?>
            <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
                    xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI"
                    xmlns:dc="http://www.omg.org/spec/DD/20100524/DC"
                    xmlns:di="http://www.omg.org/spec/DD/20100524/DI"
                    id="Definitions_1"
                    targetNamespace="http://bpmn.io/schema/bpmn">
              <bpmn:process id="Process_1" isExecutable="true">
                <bpmn:startEvent id="StartEvent_1" />
                <bpmn:task id="Task_1" name="Sample Task">
                  <bpmn:incoming>Flow_1</bpmn:incoming>
                  <bpmn:outgoing>Flow_2</bpmn:outgoing>
                </bpmn:task>
                <bpmn:endEvent id="EndEvent_1">
                  <bpmn:incoming>Flow_2</bpmn:incoming>
                </bpmn:endEvent>
                <bpmn:sequenceFlow id="Flow_1" sourceRef="StartEvent_1" targetRef="Task_1" />
                <bpmn:sequenceFlow id="Flow_2" sourceRef="Task_1" targetRef="EndEvent_1" />
              </bpmn:process>
            </bpmn:definitions>
        """.trimIndent()

        val result = bpmnAutoLayoutService.applyAutoLayout(simpleBpmn)

        assertNotNull(result, "Result should not be null")
        assertTrue(result.contains("BPMNDiagram"), "Result should contain BPMNDiagram")
        assertTrue(result.contains("BPMNPlane"), "Result should contain BPMNPlane")
        assertTrue(result.contains("BPMNShape"), "Result should contain BPMNShape elements")
        assertTrue(result.contains("BPMNEdge"), "Result should contain BPMNEdge elements")
        assertTrue(result.contains("dc:Bounds"), "Result should contain Bounds for shapes")
        assertTrue(result.contains("di:waypoint"), "Result should contain waypoints for edges")
    }

    @Test
    fun `test apply auto-layout with gateway`() {
        val bpmnWithGateway = """
            <?xml version="1.0" encoding="UTF-8"?>
            <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
                    id="Definitions_1"
                    targetNamespace="http://bpmn.io/schema/bpmn">
              <bpmn:process id="Process_1" isExecutable="true">
                <bpmn:startEvent id="StartEvent_1" />
                <bpmn:exclusiveGateway id="Gateway_1">
                  <bpmn:incoming>Flow_1</bpmn:incoming>
                  <bpmn:outgoing>Flow_2</bpmn:outgoing>
                  <bpmn:outgoing>Flow_3</bpmn:outgoing>
                </bpmn:exclusiveGateway>
                <bpmn:task id="Task_1" name="Task A">
                  <bpmn:incoming>Flow_2</bpmn:incoming>
                  <bpmn:outgoing>Flow_4</bpmn:outgoing>
                </bpmn:task>
                <bpmn:task id="Task_2" name="Task B">
                  <bpmn:incoming>Flow_3</bpmn:incoming>
                  <bpmn:outgoing>Flow_5</bpmn:outgoing>
                </bpmn:task>
                <bpmn:exclusiveGateway id="Gateway_2">
                  <bpmn:incoming>Flow_4</bpmn:incoming>
                  <bpmn:incoming>Flow_5</bpmn:incoming>
                  <bpmn:outgoing>Flow_6</bpmn:outgoing>
                </bpmn:exclusiveGateway>
                <bpmn:endEvent id="EndEvent_1">
                  <bpmn:incoming>Flow_6</bpmn:incoming>
                </bpmn:endEvent>
                <bpmn:sequenceFlow id="Flow_1" sourceRef="StartEvent_1" targetRef="Gateway_1" />
                <bpmn:sequenceFlow id="Flow_2" sourceRef="Gateway_1" targetRef="Task_1" />
                <bpmn:sequenceFlow id="Flow_3" sourceRef="Gateway_1" targetRef="Task_2" />
                <bpmn:sequenceFlow id="Flow_4" sourceRef="Task_1" targetRef="Gateway_2" />
                <bpmn:sequenceFlow id="Flow_5" sourceRef="Task_2" targetRef="Gateway_2" />
                <bpmn:sequenceFlow id="Flow_6" sourceRef="Gateway_2" targetRef="EndEvent_1" />
              </bpmn:process>
            </bpmn:definitions>
        """.trimIndent()

        val result = bpmnAutoLayoutService.applyAutoLayout(bpmnWithGateway)

        assertNotNull(result, "Result should not be null")
        assertTrue(result.contains("Gateway_1_di"), "Result should contain DI for Gateway_1")
        assertTrue(result.contains("Gateway_2_di"), "Result should contain DI for Gateway_2")
        assertTrue(result.contains("Task_1_di"), "Result should contain DI for Task_1")
        assertTrue(result.contains("Task_2_di"), "Result should contain DI for Task_2")
        assertTrue(result.contains("isMarkerVisible=\"true\""), "Exclusive gateways should have isMarkerVisible attribute")
    }

    @Test
    fun `test apply auto-layout preserves process information`() {
        val bpmnWithAttributes = """
            <?xml version="1.0" encoding="UTF-8"?>
            <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
                    xmlns:camunda="http://camunda.org/schema/1.0/bpmn"
                    id="Definitions_test"
                    targetNamespace="http://example.org/bpmn">
              <bpmn:process id="TestProcess" name="Test Process" isExecutable="true">
                <bpmn:startEvent id="Start" name="Start Event">
                  <bpmn:extensionElements>
                    <camunda:formKey>startForm</camunda:formKey>
                  </bpmn:extensionElements>
                </bpmn:startEvent>
                <bpmn:userTask id="UserTask" name="User Task" camunda:assignee="john">
                  <bpmn:incoming>Flow1</bpmn:incoming>
                </bpmn:userTask>
                <bpmn:sequenceFlow id="Flow1" sourceRef="Start" targetRef="UserTask" />
              </bpmn:process>
            </bpmn:definitions>
        """.trimIndent()

        val result = bpmnAutoLayoutService.applyAutoLayout(bpmnWithAttributes)

        assertNotNull(result, "Result should not be null")

        // Check that process attributes are preserved
        assertTrue(result.contains("id=\"TestProcess\""), "Process ID should be preserved")
        assertTrue(result.contains("name=\"Test Process\""), "Process name should be preserved")

        // Check that element names are preserved
        assertTrue(result.contains("name=\"Start Event\""), "Start event name should be preserved")
        assertTrue(result.contains("name=\"User Task\""), "User task name should be preserved")

        // Check that Camunda extensions are preserved
        assertTrue(result.contains("camunda:assignee=\"john\""), "Camunda assignee should be preserved")
        assertTrue(result.contains("camunda:formKey"), "Camunda formKey should be preserved")

        // Check that diagram information was added
        assertTrue(result.contains("BPMNDiagram"), "Diagram should be added")
        assertTrue(result.contains("BPMNShape"), "Shapes should be added")
    }

    @Test
    fun `test error handling for invalid XML`() {
        val invalidXml = "This is not valid XML"

        assertThrows(IllegalStateException::class.java) {
            bpmnAutoLayoutService.applyAutoLayout(invalidXml)
        }
    }

    @Test
    fun `test rejected layout fails fast`() {
        // Passes the cheap XML check, but the JS library rejects it while parsing
        val brokenBpmn = "<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\"><bpmn:process"

        val startTime = System.currentTimeMillis()
        val response = bpmnAutoLayoutService.applyAutoLayout(BpmnAutoLayoutRequest(brokenBpmn))
        val elapsed = System.currentTimeMillis() - startTime

        assertFalse(response.success, "Layout of broken BPMN should fail")
        assertTrue(elapsed < 10_000, "Rejected layout should fail fast, but took $elapsed ms")
    }

    @Test
    fun `test layout exceeding timeout is cancelled and pool recovers`() {
        val bigBpmn = linearBpmn(300)

        // A separate instance, so the shortened timeout does not affect the shared bean
        val service = BpmnAutoLayoutService()
        service.init()
        try {
            service.layoutTimeoutMs = 20

            val error = assertThrows(IllegalStateException::class.java) {
                service.applyAutoLayout(bigBpmn)
            }
            assertTrue(
                generateSequence<Throwable>(error) { it.cause }.any { it.message?.contains("timed out") == true },
                "Error should report the timeout, but was: $error"
            )

            service.layoutTimeoutMs = 60_000
            val result = service.applyAutoLayout(bigBpmn)
            assertTrue(result.contains("BPMNShape"), "Pool should recover with a fresh context after cancellation")
        } finally {
            service.destroy()
        }
    }

    private fun linearBpmn(tasksCount: Int): String {
        val elements = StringBuilder()
        elements.append("""<bpmn:startEvent id="Start"><bpmn:outgoing>Flow_0</bpmn:outgoing></bpmn:startEvent>""")
        for (i in 1..tasksCount) {
            elements.append(
                """<bpmn:task id="Task_$i"><bpmn:incoming>Flow_${i - 1}</bpmn:incoming>""" +
                    """<bpmn:outgoing>Flow_$i</bpmn:outgoing></bpmn:task>"""
            )
        }
        elements.append("""<bpmn:endEvent id="End"><bpmn:incoming>Flow_$tasksCount</bpmn:incoming></bpmn:endEvent>""")
        elements.append("""<bpmn:sequenceFlow id="Flow_0" sourceRef="Start" targetRef="Task_1" />""")
        for (i in 1 until tasksCount) {
            elements.append("""<bpmn:sequenceFlow id="Flow_$i" sourceRef="Task_$i" targetRef="Task_${i + 1}" />""")
        }
        elements.append("""<bpmn:sequenceFlow id="Flow_$tasksCount" sourceRef="Task_$tasksCount" targetRef="End" />""")
        return """<?xml version="1.0" encoding="UTF-8"?>""" +
            """<bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL" id="Definitions_1" """ +
            """targetNamespace="http://bpmn.io/schema/bpmn">""" +
            """<bpmn:process id="Process_1" isExecutable="true">$elements</bpmn:process></bpmn:definitions>"""
    }

    @Test
    fun `test subprocess layout`() {
        val bpmnWithSubprocess = """
            <?xml version="1.0" encoding="UTF-8"?>
            <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
                    id="Definitions_1">
              <bpmn:process id="Process_1" isExecutable="true">
                <bpmn:startEvent id="StartEvent_1" />
                <bpmn:subProcess id="SubProcess_1">
                  <bpmn:incoming>Flow_1</bpmn:incoming>
                  <bpmn:outgoing>Flow_4</bpmn:outgoing>
                  <bpmn:startEvent id="SubStart_1" />
                  <bpmn:task id="SubTask_1">
                    <bpmn:incoming>SubFlow_1</bpmn:incoming>
                    <bpmn:outgoing>SubFlow_2</bpmn:outgoing>
                  </bpmn:task>
                  <bpmn:endEvent id="SubEnd_1">
                    <bpmn:incoming>SubFlow_2</bpmn:incoming>
                  </bpmn:endEvent>
                  <bpmn:sequenceFlow id="SubFlow_1" sourceRef="SubStart_1" targetRef="SubTask_1" />
                  <bpmn:sequenceFlow id="SubFlow_2" sourceRef="SubTask_1" targetRef="SubEnd_1" />
                </bpmn:subProcess>
                <bpmn:endEvent id="EndEvent_1">
                  <bpmn:incoming>Flow_4</bpmn:incoming>
                </bpmn:endEvent>
                <bpmn:sequenceFlow id="Flow_1" sourceRef="StartEvent_1" targetRef="SubProcess_1" />
                <bpmn:sequenceFlow id="Flow_4" sourceRef="SubProcess_1" targetRef="EndEvent_1" />
              </bpmn:process>
            </bpmn:definitions>
        """.trimIndent()

        val result = bpmnAutoLayoutService.applyAutoLayout(bpmnWithSubprocess)

        assertNotNull(result, "Result should not be null")

        // Check main process diagram
        assertTrue(result.contains("BPMNDiagram_Process_1"), "Should have diagram for main process")
        assertTrue(result.contains("SubProcess_1_di"), "SubProcess should have shape")

        // Check subprocess diagram
        assertTrue(result.contains("BPMNDiagram_SubProcess_1"), "Should have separate diagram for subprocess")
        assertTrue(result.contains("SubStart_1_di"), "Subprocess start event should have shape")
        assertTrue(result.contains("SubTask_1_di"), "Subprocess task should have shape")
        assertTrue(result.contains("SubEnd_1_di"), "Subprocess end event should have shape")
    }

    @Test
    fun `test concurrent auto-layout calls`() {
        val bpmn = """
            <?xml version="1.0" encoding="UTF-8"?>
            <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
                    id="Definitions_1"
                    targetNamespace="http://bpmn.io/schema/bpmn">
              <bpmn:process id="Process_1" isExecutable="true">
                <bpmn:startEvent id="StartEvent_1">
                  <bpmn:outgoing>Flow_1</bpmn:outgoing>
                </bpmn:startEvent>
                <bpmn:task id="Task_1" name="Task A">
                  <bpmn:incoming>Flow_1</bpmn:incoming>
                  <bpmn:outgoing>Flow_2</bpmn:outgoing>
                </bpmn:task>
                <bpmn:task id="Task_2" name="Task B">
                  <bpmn:incoming>Flow_2</bpmn:incoming>
                  <bpmn:outgoing>Flow_3</bpmn:outgoing>
                </bpmn:task>
                <bpmn:endEvent id="EndEvent_1">
                  <bpmn:incoming>Flow_3</bpmn:incoming>
                </bpmn:endEvent>
                <bpmn:sequenceFlow id="Flow_1" sourceRef="StartEvent_1" targetRef="Task_1" />
                <bpmn:sequenceFlow id="Flow_2" sourceRef="Task_1" targetRef="Task_2" />
                <bpmn:sequenceFlow id="Flow_3" sourceRef="Task_2" targetRef="EndEvent_1" />
              </bpmn:process>
            </bpmn:definitions>
        """.trimIndent()

        val threads = 8
        val iterations = 5
        val executor = Executors.newFixedThreadPool(threads)
        val startLatch = CountDownLatch(1)
        try {
            val futures = (1..threads).map {
                executor.submit<List<String>> {
                    startLatch.await()
                    (1..iterations).map { bpmnAutoLayoutService.applyAutoLayout(bpmn) }
                }
            }
            startLatch.countDown()

            val results = futures.flatMap { it.get(2, TimeUnit.MINUTES) }

            assertEquals(threads * iterations, results.size)
            results.forEach {
                assertTrue(it.contains("BPMNShape"), "Result should contain BPMNShape elements")
                assertTrue(it.contains("BPMNEdge"), "Result should contain BPMNEdge elements")
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `test multiple boundary events merging into same gateway produce unique DI ids`() {
        val bpmn = """
            <?xml version="1.0" encoding="UTF-8"?>
            <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
                    id="Definitions_1"
                    targetNamespace="http://bpmn.io/schema/bpmn">
              <bpmn:process id="Process_1" isExecutable="true">
                <bpmn:startEvent id="Start_1">
                  <bpmn:outgoing>Flow_start</bpmn:outgoing>
                </bpmn:startEvent>
                <bpmn:userTask id="Task_1" name="Review">
                  <bpmn:incoming>Flow_start</bpmn:incoming>
                  <bpmn:outgoing>Flow_to_gw1</bpmn:outgoing>
                </bpmn:userTask>
                <bpmn:boundaryEvent id="Boundary_1" attachedToRef="Task_1">
                  <bpmn:outgoing>Flow_b1</bpmn:outgoing>
                </bpmn:boundaryEvent>
                <bpmn:boundaryEvent id="Boundary_2" attachedToRef="Task_1">
                  <bpmn:outgoing>Flow_b2</bpmn:outgoing>
                </bpmn:boundaryEvent>
                <bpmn:exclusiveGateway id="Gateway_1">
                  <bpmn:incoming>Flow_to_gw1</bpmn:incoming>
                  <bpmn:outgoing>Flow_gw1_merge</bpmn:outgoing>
                </bpmn:exclusiveGateway>
                <bpmn:exclusiveGateway id="Gateway_merge">
                  <bpmn:incoming>Flow_gw1_merge</bpmn:incoming>
                  <bpmn:incoming>Flow_b1</bpmn:incoming>
                  <bpmn:incoming>Flow_b2</bpmn:incoming>
                  <bpmn:outgoing>Flow_end</bpmn:outgoing>
                </bpmn:exclusiveGateway>
                <bpmn:endEvent id="End_1">
                  <bpmn:incoming>Flow_end</bpmn:incoming>
                </bpmn:endEvent>
                <bpmn:sequenceFlow id="Flow_start" sourceRef="Start_1" targetRef="Task_1" />
                <bpmn:sequenceFlow id="Flow_to_gw1" sourceRef="Task_1" targetRef="Gateway_1" />
                <bpmn:sequenceFlow id="Flow_gw1_merge" sourceRef="Gateway_1" targetRef="Gateway_merge" />
                <bpmn:sequenceFlow id="Flow_b1" sourceRef="Boundary_1" targetRef="Gateway_merge" />
                <bpmn:sequenceFlow id="Flow_b2" sourceRef="Boundary_2" targetRef="Gateway_merge" />
                <bpmn:sequenceFlow id="Flow_end" sourceRef="Gateway_merge" targetRef="End_1" />
              </bpmn:process>
            </bpmn:definitions>
        """.trimIndent()

        val result = bpmnAutoLayoutService.applyAutoLayout(bpmn)

        assertNoDuplicateIds(result)
        assertEquals(1, Regex("""id="Gateway_merge_di"""").findAll(result).count())
        assertEquals(1, Regex("""id="Flow_end_di"""").findAll(result).count())
        assertNotNull(BpmnXmlUtils.readFromString(result))
    }

    @Test
    fun `test gateway with deferred merge branch lays out all elements`() {
        val bpmn = """
            <?xml version="1.0" encoding="UTF-8"?>
            <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
                    id="Definitions_1"
                    targetNamespace="http://bpmn.io/schema/bpmn">
              <bpmn:process id="Process_1" isExecutable="true">
                <bpmn:startEvent id="Start_1">
                  <bpmn:outgoing>Flow_1</bpmn:outgoing>
                </bpmn:startEvent>
                <bpmn:exclusiveGateway id="Gateway_split">
                  <bpmn:incoming>Flow_1</bpmn:incoming>
                  <bpmn:outgoing>Flow_branch_a</bpmn:outgoing>
                  <bpmn:outgoing>Flow_direct_merge</bpmn:outgoing>
                  <bpmn:outgoing>Flow_alt_end</bpmn:outgoing>
                </bpmn:exclusiveGateway>
                <bpmn:task id="Task_a">
                  <bpmn:incoming>Flow_branch_a</bpmn:incoming>
                  <bpmn:outgoing>Flow_a_b</bpmn:outgoing>
                </bpmn:task>
                <bpmn:task id="Task_b">
                  <bpmn:incoming>Flow_a_b</bpmn:incoming>
                  <bpmn:outgoing>Flow_b_merge</bpmn:outgoing>
                </bpmn:task>
                <bpmn:exclusiveGateway id="Gateway_merge">
                  <bpmn:incoming>Flow_b_merge</bpmn:incoming>
                  <bpmn:incoming>Flow_direct_merge</bpmn:incoming>
                  <bpmn:outgoing>Flow_merge_end</bpmn:outgoing>
                </bpmn:exclusiveGateway>
                <bpmn:endEvent id="End_1">
                  <bpmn:incoming>Flow_merge_end</bpmn:incoming>
                </bpmn:endEvent>
                <bpmn:endEvent id="End_alt">
                  <bpmn:incoming>Flow_alt_end</bpmn:incoming>
                </bpmn:endEvent>
                <bpmn:sequenceFlow id="Flow_1" sourceRef="Start_1" targetRef="Gateway_split" />
                <bpmn:sequenceFlow id="Flow_branch_a" sourceRef="Gateway_split" targetRef="Task_a" />
                <bpmn:sequenceFlow id="Flow_a_b" sourceRef="Task_a" targetRef="Task_b" />
                <bpmn:sequenceFlow id="Flow_b_merge" sourceRef="Task_b" targetRef="Gateway_merge" />
                <bpmn:sequenceFlow id="Flow_direct_merge" sourceRef="Gateway_split" targetRef="Gateway_merge" />
                <bpmn:sequenceFlow id="Flow_merge_end" sourceRef="Gateway_merge" targetRef="End_1" />
                <bpmn:sequenceFlow id="Flow_alt_end" sourceRef="Gateway_split" targetRef="End_alt" />
              </bpmn:process>
            </bpmn:definitions>
        """.trimIndent()

        val result = bpmnAutoLayoutService.applyAutoLayout(bpmn)

        assertNoDuplicateIds(result)
        assertTrue(result.contains("End_alt_di"), "Deferred branch target should have DI shape")
        assertTrue(result.contains("Flow_alt_end_di"), "Deferred branch flow should have DI edge")
        assertNotNull(BpmnXmlUtils.readFromString(result))
    }

    @Test
    fun `test existing shapes with isExpanded on non-subprocess elements succeed`() {
        val bpmn = """
            <?xml version="1.0" encoding="UTF-8"?>
            <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
                    xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI"
                    xmlns:dc="http://www.omg.org/spec/DD/20100524/DC"
                    xmlns:di="http://www.omg.org/spec/DD/20100524/DI"
                    id="Definitions_1"
                    targetNamespace="http://bpmn.io/schema/bpmn">
              <bpmn:process id="Process_1" isExecutable="true">
                <bpmn:startEvent id="Start_1">
                  <bpmn:outgoing>Flow_1</bpmn:outgoing>
                </bpmn:startEvent>
                <bpmn:userTask id="Task_1" name="Task">
                  <bpmn:incoming>Flow_1</bpmn:incoming>
                  <bpmn:outgoing>Flow_2</bpmn:outgoing>
                </bpmn:userTask>
                <bpmn:endEvent id="End_1">
                  <bpmn:incoming>Flow_2</bpmn:incoming>
                </bpmn:endEvent>
                <bpmn:sequenceFlow id="Flow_1" sourceRef="Start_1" targetRef="Task_1" />
                <bpmn:sequenceFlow id="Flow_2" sourceRef="Task_1" targetRef="End_1" />
              </bpmn:process>
              <bpmndi:BPMNDiagram id="BPMNDiagram_1">
                <bpmndi:BPMNPlane id="BPMNPlane_1" bpmnElement="Process_1">
                  <bpmndi:BPMNShape id="Start_1_di" bpmnElement="Start_1" isExpanded="true">
                    <dc:Bounds x="100" y="100" width="36" height="36" />
                  </bpmndi:BPMNShape>
                  <bpmndi:BPMNShape id="Task_1_di" bpmnElement="Task_1" isExpanded="true">
                    <dc:Bounds x="200" y="80" width="100" height="80" />
                  </bpmndi:BPMNShape>
                  <bpmndi:BPMNShape id="End_1_di" bpmnElement="End_1" isExpanded="true">
                    <dc:Bounds x="360" y="100" width="36" height="36" />
                  </bpmndi:BPMNShape>
                </bpmndi:BPMNPlane>
              </bpmndi:BPMNDiagram>
            </bpmn:definitions>
        """.trimIndent()

        val result = bpmnAutoLayoutService.applyAutoLayout(bpmn)

        assertNoDuplicateIds(result)
        assertNotNull(BpmnXmlUtils.readFromString(result))
    }

    private fun assertNoDuplicateIds(xml: String) {
        val duplicates = Regex("""\bid="([^"]+)"""")
            .findAll(xml)
            .map { it.groupValues[1] }
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
        assertTrue(duplicates.isEmpty(), "Expected unique XML IDs, but found duplicates: $duplicates")
    }
}
