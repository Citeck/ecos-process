package ru.citeck.ecos.process.domain.proctask.service

import io.github.oshai.kotlinlogging.KotlinLogging
import org.camunda.bpm.engine.FormService
import org.camunda.bpm.engine.TaskService
import org.camunda.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl
import org.camunda.bpm.engine.impl.persistence.entity.TaskEntity
import org.springframework.stereotype.Service
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.data.sql.records.utils.DbDateUtils
import ru.citeck.ecos.data.sql.repo.find.DbFindRes
import ru.citeck.ecos.model.lib.attributes.dto.AttributeType
import ru.citeck.ecos.model.lib.comments.dto.CommentDto
import ru.citeck.ecos.model.lib.comments.dto.CommentTag
import ru.citeck.ecos.model.lib.comments.dto.CommentTagType
import ru.citeck.ecos.model.lib.comments.service.CommentsService
import ru.citeck.ecos.model.lib.delegation.dto.AuthDelegation
import ru.citeck.ecos.model.lib.delegation.service.DelegationService
import ru.citeck.ecos.process.domain.bpmn.engine.camunda.*
import ru.citeck.ecos.process.domain.bpmn.engine.camunda.impl.events.BpmnElementConverter
import ru.citeck.ecos.process.domain.bpmn.engine.camunda.impl.events.BpmnEventEmitter
import ru.citeck.ecos.process.domain.proctask.attssync.ProcTaskAttsSyncService
import ru.citeck.ecos.process.domain.proctask.converter.CacheableTaskConverter
import ru.citeck.ecos.process.domain.proctask.converter.TaskConverter
import ru.citeck.ecos.process.domain.proctask.dto.CompleteTaskData
import ru.citeck.ecos.process.domain.proctask.dto.ProcTaskDto
import ru.citeck.ecos.process.domain.proctask.dto.getComment
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskSqlQueryBuilder.Companion.ATT_DOCUMENT_TYPE
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskSqlQueryBuilder.Companion.ATT_DOCUMENT_TYPE_REF
import ru.citeck.ecos.records2.predicate.PredicateUtils
import ru.citeck.ecos.records2.predicate.model.*
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.dao.query.dto.query.QueryPage
import ru.citeck.ecos.records3.record.dao.query.dto.query.SortBy
import ru.citeck.ecos.txn.lib.TxnContext
import ru.citeck.ecos.webapp.api.authority.EcosAuthoritiesApi
import ru.citeck.ecos.webapp.api.entity.EntityRef
import kotlin.system.measureTimeMillis

private const val TASK_COMMENT_BROADCAST_ASPECT = "task-comments-broadcastable"

@Service
class ProcTaskServiceImpl(
    private val authoritiesApi: EcosAuthoritiesApi,
    private val camundaTaskService: TaskService,
    private val camundaTaskFormService: FormService,
    private val cacheableTaskConverter: CacheableTaskConverter,
    private val delegationService: DelegationService,
    private val commentsService: CommentsService,
    private val recordsService: RecordsService,
    private val procTaskAttsSyncService: ProcTaskAttsSyncService,
    private val taskConverter: TaskConverter,
    private val taskActorsUtils: TaskActorsUtils,
    private val procTaskAccessService: ProcTaskAccessService,
    private val processEngineConfiguration: ProcessEngineConfigurationImpl,
    private val bpmnElementConverter: BpmnElementConverter,
    private val bpmnEventEmitter: BpmnEventEmitter
) : ProcTaskService {

    companion object {
        private val log = KotlinLogging.logger {}
    }

    override fun findTasks(predicate: Predicate): DbFindRes<String> {
        return findTasks(predicate, emptyList(), QueryPage.create {})
    }

    override fun findTasks(
        predicate: Predicate,
        sortBy: List<SortBy>,
        page: QueryPage
    ): DbFindRes<String> {
        val securedPredicate = procTaskAccessService.applySearchAccessFilter(predicate)
        if (PredicateUtils.isAlwaysFalse(securedPredicate)) {
            return DbFindRes.empty()
        }

        val managerToActorsPredicate = PredicateUtils.mapValuePredicates(securedPredicate, {
            if (it.getAttribute() == ProcTaskAccessService.ATT_ACTOR_MANAGER) {
                val manager = it.getValue().asText()
                val subordinates = procTaskAccessService.getAllSubordinates(manager)
                if (subordinates.isNotEmpty()) {
                    Predicates.inVals("actor", subordinates)
                } else {
                    Predicates.alwaysFalse()
                }
            } else {
                it
            }
        }, onlyAnd = false, optimize = true, filterEmptyComposite = false) ?: VoidPredicate.INSTANCE

        var preparedPredicate = managerToActorsPredicate.transformDocumentTypeRefToDocumentTypeAtt()
        preparedPredicate = PredicateUtils.mapValuePredicates(preparedPredicate) {

            if (it.getAttribute() == ProcTaskSqlQueryBuilder.ATT_PRIORITY && it.getValue().isTextual()) {
                it.setValue(it.getValue().asInt())
            }

            val attType = procTaskAttsSyncService.getTaskAttTypeOrTextDefault(it.getAttribute())
            if ((attType == AttributeType.DATE || attType == AttributeType.DATETIME) && it.getValue().isTextual()) {
                val value = it.getValue()
                val textVal = DbDateUtils.normalizeDateTimePredicateValue(
                    value.asText(),
                    true
                )
                val rangeDelimIdx = textVal.indexOf('/')

                val newPred = if (rangeDelimIdx > 0 && textVal.length > rangeDelimIdx + 1) {

                    val rangeFrom = textVal.substring(0, rangeDelimIdx)
                    val rangeTo = textVal.substring(rangeDelimIdx + 1)

                    AndPredicate.of(
                        ValuePredicate.ge(it.getAttribute(), rangeFrom),
                        ValuePredicate.lt(it.getAttribute(), rangeTo)
                    )
                } else {
                    ValuePredicate(it.getAttribute(), it.getType(), textVal)
                }

                newPred
            } else if (it.getAttribute() == ProcTaskSqlQueryBuilder.ATT_ACTOR && it.getValue().isTextual()) {
                var actor = it.getValue().asText()
                if (actor == "\$CURRENT") {
                    actor = AuthContext.getCurrentUser()
                }

                if (!AuthContext.isRunAsSystemOrAdmin() && actor != AuthContext.getCurrentUser()) {
                    return@mapValuePredicates it
                }

                val delegations: List<AuthDelegation>
                val delegationsGetTime = measureTimeMillis {
                    delegations = delegationService.getActiveAuthDelegations(actor, emptyList())
                }
                log.debug { "Get active auth delegations: $delegationsGetTime ms" }
                if (delegations.isNotEmpty()) {
                    val actorsVariants = mutableListOf<Predicate>()
                    actorsVariants.add(it)
                    delegations.forEach { delegation ->
                        val delegatedAuthorities = delegation.delegatedAuthorities
                            .map { auth -> authoritiesApi.getAuthorityName(auth) }
                            .filter { auth -> auth.isNotBlank() && !auth.startsWith(AuthRole.PREFIX) }
                            .distinct()
                        if (delegatedAuthorities.isEmpty()) {
                            return@forEach
                        }
                        val delegationConditions = mutableListOf<Predicate>()
                        delegationConditions.add(
                            Predicates.`in`(
                                ProcTaskSqlQueryBuilder.ATT_ACTORS,
                                delegatedAuthorities
                            )
                        )
                        if (delegation.delegatedTypes.isNotEmpty()) {
                            delegationConditions.add(
                                Predicates.inVals(ATT_DOCUMENT_TYPE, delegation.delegatedTypes)
                            )
                        } else {
                            delegationConditions.add(
                                Predicates.notEmpty(ATT_DOCUMENT_TYPE)
                            )
                        }
                        actorsVariants.add(AndPredicate.of(delegationConditions))
                    }
                    if (actorsVariants.size > 1) {
                        OrPredicate.of(actorsVariants)
                    } else {
                        it
                    }
                } else {
                    it
                }
            } else {
                it
            }
        } ?: VoidPredicate.INSTANCE

        if (PredicateUtils.isAlwaysFalse(preparedPredicate)) {
            return DbFindRes.empty()
        }

        return ProcTaskSqlQueryBuilder(
            authoritiesApi,
            camundaTaskService,
            procTaskAttsSyncService,
            processEngineConfiguration
        )
            .addConditions(preparedPredicate)
            .setPage(page.skipCount, page.maxItems)
            .setSorting(sortBy)
            .selectTasks()
    }

    override fun getTasksByProcess(processInstanceId: String): List<ProcTaskDto> {
        return camundaTaskService.createTaskQuery()
            .processInstanceId(processInstanceId)
            .initializeFormKeys()
            .list()
            .map { taskConverter.toProcTask(it) }
    }

    override fun getTasksByProcessForCurrentUser(processInstanceId: String): List<ProcTaskDto> {
        log.debug {
            "getTasksByProcessForCurrentUser: processInstanceId=$processInstanceId "
        }

        return getTasksByProcess(processInstanceId).filter {
            taskActorsUtils.isCurrentUserTaskActorOrDelegate(it)
        }
    }

    override fun getTasksByDocument(document: String): List<ProcTaskDto> {
        return camundaTaskService.createTaskQuery()
            .processVariableValueEquals(BPMN_DOCUMENT_REF, document)
            .initializeFormKeys()
            .list()
            // A query can return a completed task before its deletion is flushed.
            // Check the engine entity before conversion can reuse a stale cached DTO.
            .filterNot { it is TaskEntity && it.isDeleted }
            .map { taskConverter.toProcTask(it) }
    }

    override fun getTasksByDocumentForCurrentUser(document: String): List<ProcTaskDto> {
        log.debug {
            "getTasksByDocumentForCurrentUser: document=$document"
        }

        return getTasksByDocument(document).filter {
            taskActorsUtils.isCurrentUserTaskActorOrDelegate(it)
        }
    }

    override fun getTaskIdsByDocumentType(documentType: String): List<String> {
        return camundaTaskService.createTaskQuery()
            .processVariableValueEquals(BPMN_DOCUMENT_TYPE, documentType)
            .list()
            .map {
                it.id
            }
    }

    override fun getTaskIdsByDocumentType(documentType: String, skipCount: Int, maxCount: Int): List<String> {
        return camundaTaskService.createTaskQuery()
            .processVariableValueEquals(BPMN_DOCUMENT_TYPE, documentType)
            .listPage(skipCount, maxCount)
            .map {
                it.id
            }
    }

    override fun getTaskById(taskId: String): ProcTaskDto? {
        val result: ProcTaskDto?
        val time = measureTimeMillis {
            result = camundaTaskService.createTaskQuery()
                .taskId(taskId)
                .initializeFormKeys()
                .singleResult()
                ?.let { taskConverter.toProcTask(it) }
        }

        log.trace { "Get Camunda Task by id: time=$time ms" }

        return result
    }

    override fun getTasksByIds(taskIds: List<String>): List<ProcTaskDto?> {
        val result: List<ProcTaskDto?>
        val time = measureTimeMillis {
            result = camundaTaskService.createTaskQuery()
                .taskIdIn(*taskIds.toTypedArray())
                .initializeFormKeys()
                .list()
                .map {
                    val procTask: ProcTaskDto?
                    val time = measureTimeMillis {
                        procTask = taskConverter.toProcTask(it)
                    }

                    log.trace { "Task to procTask: $time ms" }

                    procTask
                }
        }

        log.debug { "Get Camunda Tasks by ids: $time ms" }

        return result
    }

    override fun completeTask(completeData: CompleteTaskData) {
        val taskLocalVariables = mutableMapOf<String, Any?>()
        with(completeData) {
            val taskId = task.id
            val currentUser = AuthContext.getCurrentUser()
            val currentAuthorities = AuthContext.getCurrentAuthorities().toSet()

            val completedOnBehalfOf = getCompletedOnBehalfOfValue(completeData.task, currentUser, currentAuthorities)

            taskLocalVariables[BPMN_TASK_COMPLETED_BY] = currentUser

            if (completedOnBehalfOf.isNotEmpty()) {
                taskLocalVariables[BPMN_TASK_COMPLETED_ON_BEHALF_OF] = completedOnBehalfOf
            }

            val completionVariables = variables.toMutableMap()
            completionVariables[outcome.outcomeId()] = outcome.value
            completionVariables[outcome.nameId()] = outcome.name.toString()
            completionVariables[BPMN_LAST_TASK_COMPLETOR] = currentUser

            val taskComment = getComment()
            completionVariables[BPMN_COMMENT] = taskComment
            taskLocalVariables[BPMN_TASK_COMMENT_LOCAL] = taskComment
            variables[BPMN_LA_COMPLETE_KEY]?.let { taskLocalVariables[BPMN_LA_COMPLETE_KEY] = it }
            completionVariables.remove(BPMN_LA_COMPLETE_KEY)

            log.debug {
                "Complete task: taskId=$taskId, outcome=$outcome, variables=$completionVariables, " +
                    "taskLocalVariables=$taskLocalVariables"
            }

            cacheableTaskConverter.removeFromActualTaskCache(taskId)

            try {
                camundaTaskService.setVariablesLocal(taskId, taskLocalVariables)
                camundaTaskFormService.submitTaskForm(taskId, completionVariables)
            } catch (e: Exception) {
                try {
                    val taskEvent = bpmnElementConverter.toUserTaskEvent(
                        completeData,
                        taskLocalVariables
                    )
                    taskEvent.errorMessage = e.message
                    taskEvent.errorStackTrace = e.stackTraceToString()

                    AuthContext.runAsSystem {
                        TxnContext.doInNewTxn {
                            bpmnEventEmitter.emitUserTaskCompleteErrorEvent(taskEvent)
                        }
                    }
                } catch (ex: Exception) {
                    e.addSuppressed(ex)
                }
                throw e
            }

            taskComment?.let {
                createTaskCommentIfRequired(it, task)
            }
        }
    }

    private fun createTaskCommentIfRequired(comment: String, task: ProcTaskDto) {
        if (comment.isBlank() || task.documentRef.isEmpty()) {
            return
        }

        val hasNoBroadcastCommentsAspect = recordsService.getAtt(
            task.documentRef,
            "_aspects._has.$TASK_COMMENT_BROADCAST_ASPECT?bool!"
        ).asBoolean().not()
        if (hasNoBroadcastCommentsAspect) {
            return
        }

        val broadcastCommentsDisabled = recordsService.getAtt(
            task.documentRef,
            "$TASK_COMMENT_BROADCAST_ASPECT:broadcastComments?bool"
        ).asBoolean(true).not()
        if (broadcastCommentsDisabled) {
            return
        }

        val commentDto = CommentDto(
            text = comment,
            record = task.documentRef,
            tags = listOf(
                CommentTag(
                    type = CommentTagType.TASK,
                    name = task.name
                )
            )
        )

        commentsService.createComment(commentDto)
    }

    private fun getCompletedOnBehalfOfValue(
        task: ProcTaskDto,
        currentUser: String,
        currentAuthorities: Set<String>
    ): String {

        if (task.assignee.getLocalId() == currentUser) {
            return ""
        }
        val candidatesRefs = HashSet(task.candidateUsers)
        candidatesRefs.addAll(task.candidateGroups)
        val candidates = authoritiesApi.getAuthorityNames(candidatesRefs.toList())

        if (task.assignee.isEmpty() && candidates.any { currentAuthorities.contains(it) }) {
            return ""
        }
        val documentType = task.documentType
        if (documentType.isNullOrBlank()) {
            return ""
        }
        val delegations = delegationService.getActiveAuthDelegations(
            currentUser,
            listOf(documentType)
        )
        val delegation = if (task.assignee.isNotEmpty()) {
            delegations.find { delegation ->
                delegation.delegatedAuthorities.contains(task.assignee.getLocalId())
            }
        } else {
            delegations.find { delegation ->
                candidates.any { delegation.delegatedAuthorities.contains(it) }
            }
        }
        if (delegation == null) {
            return ""
        }
        return delegation.delegator
    }

    override fun getVariables(taskId: String): Map<String, Any?> {
        return camundaTaskService.getVariables(taskId)
    }

    override fun getVariable(taskId: String, variableName: String): Any? {
        return camundaTaskService.getVariable(taskId, variableName)
    }

    override fun getVariablesLocal(taskId: String): Map<String, Any?> {
        return camundaTaskService.getVariablesLocal(taskId)
    }

    override fun getVariablesLocal(taskId: String, variableNames: List<String>): Map<String, Any?> {
        return camundaTaskService.getVariablesLocal(taskId, variableNames)
    }

    override fun setVariablesLocal(taskId: String, variables: Map<String, Any?>) {
        camundaTaskService.setVariablesLocal(taskId, variables)
    }

    override fun getVariableLocal(taskId: String, variableName: String): Any? {
        return camundaTaskService.getVariableLocal(taskId, variableName)
    }

    override fun claimTask(taskId: String, userId: String) {
        camundaTaskService.claim(taskId, userId)
        moveCandidatesToOriginalAtts(taskId)

        cacheableTaskConverter.removeFromActualTaskCache(taskId)
    }

    override fun unclaimTask(taskId: String) {
        camundaTaskService.setAssignee(taskId, null)
        returnCandidatesFromOriginalAtts(taskId)

        cacheableTaskConverter.removeFromActualTaskCache(taskId)
    }

    override fun setAssignee(taskId: String, userId: String) {
        camundaTaskService.setAssignee(taskId, userId)
        moveCandidatesToOriginalAtts(taskId)

        cacheableTaskConverter.removeFromActualTaskCache(taskId)
    }

    private fun moveCandidatesToOriginalAtts(taskId: String) {
        camundaTaskService.getIdentityLinksForTask(taskId)?.run {
            val (candidateUsers, candidateGroups) = splitToUserGroupCandidates()

            if (candidateUsers.isNotEmpty()) {
                camundaTaskService.setVariableLocal(
                    taskId,
                    BPMN_TASK_CANDIDATES_USER_ORIGINAL,
                    candidateUsers.toList()
                )
            }

            if (candidateGroups.isNotEmpty()) {
                camundaTaskService.setVariableLocal(
                    taskId,
                    BPMN_TASK_CANDIDATES_GROUP_ORIGINAL,
                    candidateGroups.toList()
                )
            }

            log.debug {
                "Move candidates to original attributes: taskId=$taskId, " +
                    "users=$candidateUsers, groups=$candidateGroups"
            }

            candidateUsers.forEach { camundaTaskService.deleteCandidateUser(taskId, it) }
            candidateGroups.forEach { camundaTaskService.deleteCandidateGroup(taskId, it) }
        }
    }

    private fun returnCandidatesFromOriginalAtts(taskId: String) {
        @Suppress("UNCHECKED_CAST")
        val originalCandidateUsers = camundaTaskService.getVariableLocal(
            taskId,
            BPMN_TASK_CANDIDATES_USER_ORIGINAL
        ) as? List<String>? ?: emptyList()

        originalCandidateUsers.forEach {
            camundaTaskService.addCandidateUser(taskId, it)
        }

        @Suppress("UNCHECKED_CAST")
        val originalCandidateGroups = camundaTaskService.getVariableLocal(
            taskId,
            BPMN_TASK_CANDIDATES_GROUP_ORIGINAL
        ) as? List<String>? ?: emptyList()

        originalCandidateGroups.forEach {
            camundaTaskService.addCandidateGroup(taskId, it)
        }

        log.debug {
            "Return candidates from original attributes: taskId=$taskId, " +
                "users=$originalCandidateUsers, groups=$originalCandidateGroups"
        }

        camundaTaskService.removeVariableLocal(taskId, BPMN_TASK_CANDIDATES_USER_ORIGINAL)
        camundaTaskService.removeVariableLocal(taskId, BPMN_TASK_CANDIDATES_GROUP_ORIGINAL)
    }

    private fun Predicate.transformDocumentTypeRefToDocumentTypeAtt(): Predicate {
        var predicate = PredicateUtils.mapAttributePredicates(this) {
            if (it.getAttribute() == ATT_DOCUMENT_TYPE_REF) {
                it.setAttribute(ATT_DOCUMENT_TYPE)
            }
            it
        } ?: VoidPredicate.INSTANCE

        predicate = PredicateUtils.mapValuePredicates(predicate) {
            if (it.getAttribute() == ATT_DOCUMENT_TYPE) {
                val value = it.getValue()
                if (value.isNull()) {
                    return@mapValuePredicates if (it.getType() == ValuePredicate.Type.EQ) {
                        Predicates.empty(ATT_DOCUMENT_TYPE)
                    } else {
                        Predicates.alwaysFalse()
                    }
                }
                if (value.isTextual()) {
                    it.setValue(EntityRef.valueOf(value.asText()).getLocalId())
                } else if (value.isArray()) {
                    val normalized = value.mapNotNull { elem ->
                        if (elem.isTextual() && elem.asText().isNotBlank()) {
                            EntityRef.valueOf(elem.asText()).getLocalId().takeIf { id -> id.isNotBlank() }
                        } else {
                            null
                        }
                    }
                    if (normalized.isEmpty()) {
                        return@mapValuePredicates Predicates.alwaysFalse()
                    }
                    it.setValue(normalized)
                }
                val type = when (it.getType()) {
                    ValuePredicate.Type.CONTAINS,
                    ValuePredicate.Type.LIKE -> ValuePredicate.Type.EQ

                    else -> it.getType()
                }
                it.setType(type)
            }
            it
        } ?: VoidPredicate.INSTANCE

        return predicate
    }
}
