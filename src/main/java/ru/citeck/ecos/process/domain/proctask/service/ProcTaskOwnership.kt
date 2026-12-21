package ru.citeck.ecos.process.domain.proctask.service

import org.springframework.stereotype.Component
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.model.lib.delegation.service.DelegationService
import ru.citeck.ecos.model.lib.permissions.dto.PermissionType
import ru.citeck.ecos.process.domain.proctask.dto.ProcTaskDto
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.webapp.api.constants.AppName
import ru.citeck.ecos.webapp.api.entity.EntityRef

const val TASK_OWNERSHIP_REASSIGN_ALLOWED_GROUP = "GROUP_WORKFLOW_TASKS_REASSIGN_ALLOWED"

@Component
class ProcTaskOwnership(
    private val procTaskService: ProcTaskService,
    private val delegationService: DelegationService,
    private val recordsService: RecordsService,
    private val taskActorsUtils: TaskActorsUtils,
    private val procTaskAccessService: ProcTaskAccessService
) {

    companion object {
        private const val PERSON_SOURCE_ID = "person"
        private const val PERSON_AUTHORITIES_LIST_ATT = "authorities.list[]"
    }

    fun performAction(data: TaskOwnershipChangeData) {
        with(data) {
            val task = procTaskService.getTaskById(taskId) ?: error("Task with id $taskId found")

            checkPermission(task)

            when (action) {
                TaskOwnershipAction.CLAIM -> procTaskService.claimTask(taskId, userId)
                TaskOwnershipAction.UNCLAIM -> procTaskService.unclaimTask(taskId)
                TaskOwnershipAction.CHANGE -> {
                    procTaskService.setAssignee(taskId, userId)

                    val currentUser = AuthContext.getCurrentUser()

                    if (task.documentRef.isNotEmpty() && dontHaveReadPermsToRecord(userId, task.documentRef)) {
                        delegationService.delegatePermission(task.documentRef, PermissionType.READ, currentUser, userId)
                    }
                }
            }
        }
    }

    private fun dontHaveReadPermsToRecord(userId: String, record: EntityRef): Boolean {
        val userAuthorities = recordsService.getAtt(
            EntityRef.create(AppName.EMODEL, PERSON_SOURCE_ID, userId),
            PERSON_AUTHORITIES_LIST_ATT
        ).asStrList()

        return AuthContext.runAs(userId, userAuthorities) {
            !recordsService.getAtt(
                record,
                "permissions._has.Read?bool!"
            ).asBoolean()
        }
    }

    private fun checkPermission(task: ProcTaskDto) {
        if (AuthContext.isRunAsAdmin() || AuthContext.isRunAsSystem()) {
            return
        }

        if (taskActorsUtils.isCurrentUserTaskActorOrDelegate(task)) {
            return
        }

        if (AuthContext.getCurrentAuthorities().contains(TASK_OWNERSHIP_REASSIGN_ALLOWED_GROUP) &&
            procTaskAccessService.filterReadableTasks(listOf(task)).isNotEmpty()
        ) {
            return
        }

        error("Change task ownership not allowed.")
    }
}

data class TaskOwnershipChangeData(
    val action: TaskOwnershipAction,
    val taskId: String,
    val userId: String
)

enum class TaskOwnershipAction(val action: String) {
    CLAIM("claim"),
    UNCLAIM("unclaim"),
    CHANGE("change")
}
