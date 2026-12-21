package ru.citeck.ecos.process.domain.proctask.service

import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.stereotype.Component
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthGroup
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.model.lib.delegation.service.DelegationService
import ru.citeck.ecos.process.domain.proctask.api.records.ProcTaskRecords
import ru.citeck.ecos.process.domain.proctask.dto.ProcTaskDto
import ru.citeck.ecos.webapp.api.authority.EcosAuthoritiesApi
import ru.citeck.ecos.webapp.api.entity.EntityRef

@Component
class TaskActorsUtils(
    private val authorityService: EcosAuthoritiesApi,
    private val delegationService: DelegationService
) {

    companion object {
        private val log = KotlinLogging.logger {}
    }

    fun filterDirectActorOrDelegate(tasks: List<ProcTaskDto>): Set<String> {
        if (tasks.isEmpty()) {
            return emptySet()
        }
        val currentUser = AuthContext.getCurrentUser()
        if (currentUser.isBlank()) {
            return emptySet()
        }

        val currentUserRef = authorityService.getAuthorityRef(currentUser)
        val currentAuthoritiesRefs = authorityService.getAuthorityRefs(AuthContext.getCurrentAuthorities()).toSet()

        val allowedIds = HashSet<String>()
        val needDelegationCheck = mutableListOf<ProcTaskDto>()

        for (task in tasks) {
            if (isDirectActor(task.assignee, task.candidateUsers, task.candidateGroups, currentUserRef, currentAuthoritiesRefs)) {
                allowedIds.add(task.id)
            } else if (!task.documentType.isNullOrBlank()) {
                needDelegationCheck.add(task)
            }
        }

        if (needDelegationCheck.isEmpty()) {
            return allowedIds
        }

        val delegatedRefsByDocType = HashMap<String, Pair<Set<EntityRef>, Set<EntityRef>>>()
        for (task in needDelegationCheck) {
            val docType = task.documentType ?: continue
            val (usersRefs, groupsRefs) = delegatedRefsByDocType.getOrPut(docType) {
                resolveDelegatedRefs(currentUser, docType)
            }
            if (matchesDelegatedRefs(task.assignee, task.candidateUsers, task.candidateGroups, usersRefs, groupsRefs)) {
                allowedIds.add(task.id)
            }
        }

        return allowedIds
    }

    private fun isDirectActor(
        assignee: EntityRef,
        candidateUsers: List<EntityRef>,
        candidateGroups: List<EntityRef>,
        currentUserRef: EntityRef,
        currentAuthoritiesRefs: Set<EntityRef>
    ): Boolean {
        return if (assignee.isNotEmpty()) {
            assignee == currentUserRef
        } else {
            candidateUsers.contains(currentUserRef) || candidateGroups.any { it in currentAuthoritiesRefs }
        }
    }

    private fun resolveDelegatedRefs(currentUser: String, documentType: String): Pair<Set<EntityRef>, Set<EntityRef>> {
        val delegations = delegationService.getActiveAuthDelegations(
            currentUser,
            listOf(documentType)
        )
        if (delegations.isEmpty()) {
            return emptySet<EntityRef>() to emptySet()
        }
        val users = LinkedHashSet<String>()
        val groups = LinkedHashSet<String>()
        for (delegation in delegations) {
            for (rawAuth in delegation.delegatedAuthorities) {
                val normalized = authorityService.getAuthorityName(rawAuth)
                if (normalized.isBlank() || normalized.startsWith(AuthRole.PREFIX)) {
                    continue
                }
                if (normalized.startsWith(AuthGroup.PREFIX)) {
                    groups.add(normalized)
                } else {
                    users.add(normalized)
                }
            }
        }
        val usersRefs = if (users.isNotEmpty()) authorityService.getAuthorityRefs(users.toList()).toSet() else emptySet()
        val groupsRefs = if (groups.isNotEmpty()) authorityService.getAuthorityRefs(groups.toList()).toSet() else emptySet()
        return usersRefs to groupsRefs
    }

    private fun matchesDelegatedRefs(
        assignee: EntityRef,
        candidateUsers: List<EntityRef>,
        candidateGroups: List<EntityRef>,
        usersRefs: Set<EntityRef>,
        groupsRefs: Set<EntityRef>
    ): Boolean {
        return if (assignee.isNotEmpty()) {
            assignee in usersRefs
        } else {
            candidateUsers.any { it in usersRefs } || candidateGroups.any { it in groupsRefs }
        }
    }

    private fun isCurrentUserTaskActorOrDelegate(
        taskId: String,
        assignee: EntityRef,
        candidateUsers: List<EntityRef>,
        candidateGroups: List<EntityRef>,
        documentType: String?
    ): Boolean {
        val currentUser = AuthContext.getCurrentUser()
        if (currentUser.isBlank()) {
            return false
        }
        val currentAuthorities = AuthContext.getCurrentAuthorities()

        val currentUserRef = authorityService.getAuthorityRef(currentUser)
        val currentAuthoritiesRefs = authorityService.getAuthorityRefs(currentAuthorities).toSet()

        log.trace { "Is task actor: \ntaskId=$taskId \nuser=$currentUserRef \nuserAuthorities=$currentAuthoritiesRefs" }

        if (isDirectActor(assignee, candidateUsers, candidateGroups, currentUserRef, currentAuthoritiesRefs)) {
            return true
        }

        if (documentType.isNullOrBlank()) {
            return false
        }
        val (usersRefs, groupsRefs) = resolveDelegatedRefs(currentUser, documentType)
        return matchesDelegatedRefs(assignee, candidateUsers, candidateGroups, usersRefs, groupsRefs)
    }

    fun isCurrentUserTaskActorOrDelegate(procTaskDto: ProcTaskDto): Boolean {
        return isCurrentUserTaskActorOrDelegate(
            procTaskDto.id,
            procTaskDto.assignee,
            procTaskDto.candidateUsers,
            procTaskDto.candidateGroups,
            procTaskDto.documentType
        )
    }

    fun isCurrentUserTaskActorOrDelegate(procTaskRecord: ProcTaskRecords.ProcTaskRecord): Boolean {
        return isCurrentUserTaskActorOrDelegate(
            procTaskRecord.id,
            procTaskRecord.assignee,
            procTaskRecord.candidateUsers,
            procTaskRecord.candidateGroups,
            procTaskRecord.documentType
        )
    }
}
