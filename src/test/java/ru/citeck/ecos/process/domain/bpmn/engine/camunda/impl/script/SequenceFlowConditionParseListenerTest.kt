package ru.citeck.ecos.process.domain.bpmn.engine.camunda.impl.script

import org.assertj.core.api.Assertions.assertThat
import org.camunda.bpm.engine.impl.Condition
import org.camunda.bpm.engine.impl.bpmn.parser.BpmnParse
import org.camunda.bpm.engine.impl.persistence.entity.ProcessDefinitionEntity
import org.camunda.bpm.engine.impl.pvm.process.TransitionImpl
import org.camunda.bpm.engine.impl.util.xml.Element
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.xml.sax.helpers.AttributesImpl
import ru.citeck.ecos.process.domain.bpmn.utils.ProcUtils

class SequenceFlowConditionParseListenerTest {

    private val procUtils = Mockito.mock(ProcUtils::class.java)
    private val listener = SequenceFlowConditionParseListener(procUtils)

    @Test
    fun `wraps sequence flow condition in RunAsWsSystemCondition`() {
        val processDefinition = ProcessDefinitionEntity().apply { key = "wsSys..testProcess" }
        val transition = TransitionImpl("flow1", processDefinition)
        val raw = Mockito.mock(Condition::class.java)
        transition.setProperty(BpmnParse.PROPERTYNAME_CONDITION, raw)

        listener.parseSequenceFlow(flowElement(), processDefinition, transition)

        val wrapped = transition.getProperty(BpmnParse.PROPERTYNAME_CONDITION)
        assertThat(wrapped).isInstanceOf(SequenceFlowConditionParseListener.RunAsWsSystemCondition::class.java)
        assertThat((wrapped as SequenceFlowConditionParseListener.RunAsWsSystemCondition).impl).isSameAs(raw)
    }

    @Test
    fun `does not double wrap an already wrapped condition`() {
        val processDefinition = ProcessDefinitionEntity().apply { key = "testProcess" }
        val transition = TransitionImpl("flow1", processDefinition)
        val raw = Mockito.mock(Condition::class.java)
        transition.setProperty(BpmnParse.PROPERTYNAME_CONDITION, raw)

        listener.parseSequenceFlow(flowElement(), processDefinition, transition)
        val first = transition.getProperty(BpmnParse.PROPERTYNAME_CONDITION)
        listener.parseSequenceFlow(flowElement(), processDefinition, transition)
        val second = transition.getProperty(BpmnParse.PROPERTYNAME_CONDITION)

        assertThat(second).isSameAs(first)
    }

    @Test
    fun `leaves unconditional sequence flow untouched`() {
        val processDefinition = ProcessDefinitionEntity().apply { key = "testProcess" }
        val transition = TransitionImpl("flow1", processDefinition)

        listener.parseSequenceFlow(flowElement(), processDefinition, transition)

        assertThat(transition.getProperty(BpmnParse.PROPERTYNAME_CONDITION)).isNull()
    }

    private fun flowElement(): Element {
        return Element("http://www.omg.org/spec/BPMN/20100524/MODEL", "sequenceFlow", "bpmn:sequenceFlow", AttributesImpl(), null)
    }
}
