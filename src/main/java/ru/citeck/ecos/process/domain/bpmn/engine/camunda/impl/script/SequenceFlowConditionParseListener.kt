package ru.citeck.ecos.process.domain.bpmn.engine.camunda.impl.script

import org.camunda.bpm.engine.delegate.DelegateExecution
import org.camunda.bpm.engine.delegate.VariableScope
import org.camunda.bpm.engine.impl.Condition
import org.camunda.bpm.engine.impl.bpmn.parser.AbstractBpmnParseListener
import org.camunda.bpm.engine.impl.bpmn.parser.BpmnParse
import org.camunda.bpm.engine.impl.persistence.entity.ProcessDefinitionEntity
import org.camunda.bpm.engine.impl.pvm.process.ScopeImpl
import org.camunda.bpm.engine.impl.pvm.process.TransitionImpl
import org.camunda.bpm.engine.impl.util.xml.Element
import org.springframework.stereotype.Component
import ru.citeck.ecos.process.domain.bpmn.utils.ProcUtils

/**
 * Wraps sequence-flow conditions (`SCRIPT` / `EXPRESSION` / `OUTCOME`) in the process definition's
 * system context — the workspace-system user for a workspace process and system for a global one —
 * matching [ScriptTaskParseListener] and [ru.citeck.ecos.process.domain.bpmn.engine.camunda.impl.aitask.AiTaskParseListener].
 *
 * Without this wrapper, a sequence-flow condition evaluated synchronously after a user task completion
 * inherits the completing user's [ru.citeck.ecos.context.lib.auth.AuthContext]. If a preceding status
 * change revokes that user's READ access to the document, `document.load(...)` inside downstream
 * gateway conditions silently returns empty values and misroutes the process.
 *
 * Must stay registered in [ru.citeck.ecos.process.domain.bpmn.engine.camunda.config.EcosCamundaParseListenerPlugin] —
 * a listener that is only annotated with `@Component` never reaches the engine.
 */
@Component
class SequenceFlowConditionParseListener(
    private val procUtils: ProcUtils
) : AbstractBpmnParseListener() {

    override fun parseSequenceFlow(
        sequenceFlowElement: Element,
        scopeElement: ScopeImpl,
        transition: TransitionImpl
    ) {
        val condition = transition.getProperty(BpmnParse.PROPERTYNAME_CONDITION) as? Condition ?: return
        if (condition is RunAsWsSystemCondition) {
            return
        }
        val procDefKey = (transition.processDefinition as? ProcessDefinitionEntity)?.key ?: return
        transition.setProperty(
            BpmnParse.PROPERTYNAME_CONDITION,
            RunAsWsSystemCondition(procUtils, procDefKey, condition)
        )
    }

    class RunAsWsSystemCondition(
        private val procUtils: ProcUtils,
        private val procDefKey: String,
        val impl: Condition
    ) : Condition {

        override fun evaluate(execution: DelegateExecution): Boolean {
            return procUtils.runAsWsSystemIfRequiredForProcDef(procDefKey) {
                impl.evaluate(execution)
            }
        }

        override fun evaluate(scope: VariableScope, execution: DelegateExecution): Boolean {
            return procUtils.runAsWsSystemIfRequiredForProcDef(procDefKey) {
                impl.evaluate(scope, execution)
            }
        }

        override fun tryEvaluate(scope: VariableScope, execution: DelegateExecution): Boolean {
            return procUtils.runAsWsSystemIfRequiredForProcDef(procDefKey) {
                impl.tryEvaluate(scope, execution)
            }
        }
    }
}
