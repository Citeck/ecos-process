package ru.citeck.ecos.process.domain.proctask.service

import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.stereotype.Service
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.process.domain.proctask.dto.ProcTaskDto
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskSqlQueryBuilder.Companion.ATT_ACTOR
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskSqlQueryBuilder.Companion.ATT_ASSIGNEE
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskSqlQueryBuilder.Companion.ATT_DOCUMENT
import ru.citeck.ecos.process.domain.proctask.service.ProcTaskSqlQueryBuilder.Companion.ATT_MAIN_DOCUMENT_REF
import ru.citeck.ecos.records2.predicate.PredicateService
import ru.citeck.ecos.records2.predicate.PredicateUtils
import ru.citeck.ecos.records2.predicate.model.AndPredicate
import ru.citeck.ecos.records2.predicate.model.OrPredicate
import ru.citeck.ecos.records2.predicate.model.Predicate
import ru.citeck.ecos.records2.predicate.model.Predicates
import ru.citeck.ecos.records2.predicate.model.ValuePredicate
import ru.citeck.ecos.records2.predicate.model.VoidPredicate
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.records3.record.dao.query.dto.query.SortBy
import ru.citeck.ecos.webapp.api.authority.EcosAuthoritiesApi
import ru.citeck.ecos.webapp.api.entity.EntityRef

@Service
class ProcTaskAccessService(
    private val authoritiesApi: EcosAuthoritiesApi,
    private val recordsService: RecordsService,
    private val taskActorsUtils: TaskActorsUtils
) {

    companion object {
        private val log = KotlinLogging.logger {}

        const val ATT_ACTOR_MANAGER = "actorManager"
        private const val PERSON_SOURCE_ID = "emodel/person"
        private const val READ_PERMISSION_ATT = "permissions._has.Read?bool!"
        private const val DOC_PERM_BATCH_SIZE = 100
        private const val MAX_DOC_PERM_INDIVIDUAL_FALLBACK = 10
        private const val MAX_SEARCH_DOC_REFS_FOR_FAST_PATH = 100
        private const val SUBORDINATES_MANAGER_BATCH_SIZE = 100
        private const val SUBORDINATES_PAGE_SIZE = 300
        private const val MAX_SUBORDINATES = 10_000
    }

    fun applySearchAccessFilter(predicate: Predicate): Predicate {
        if (AuthContext.isRunAsSystemOrAdmin()) {
            return predicate
        }
        if (PredicateUtils.isAlwaysFalse(predicate)) {
            return predicate
        }
        val currentUser = AuthContext.getCurrentUser()
        if (currentUser.isBlank()) {
            return Predicates.alwaysFalse()
        }

        val topLevelConjuncts = extractTopLevelAndPredicates(predicate)
        if (isScopedToCurrentUserOrSubordinates(topLevelConjuncts, currentUser)) {
            return predicate
        }

        val documentConjuncts = extractTopLevelDocumentConjuncts(topLevelConjuncts)
        if (documentConjuncts.isNotEmpty()) {
            val allDocRefs = documentConjuncts.flatMap { it.refs }.distinct()
            if (allDocRefs.size <= MAX_SEARCH_DOC_REFS_FOR_FAST_PATH) {
                val readPermissions = hasDocumentReadPermission(allDocRefs)

                if (documentConjuncts.any { conjunct -> conjunct.refs.all { readPermissions[it] == true } }) {
                    return predicate
                }

                val readableDocPredicates = documentConjuncts.mapNotNull { conjunct ->
                    val readableRefs = conjunct.refs.filter { readPermissions[it] == true }.distinct()
                    if (readableRefs.isEmpty()) {
                        null
                    } else {
                        Predicates.inVals(conjunct.attribute, readableRefs.map { it.toString() })
                    }
                }
                if (readableDocPredicates.isNotEmpty()) {
                    val accessPredicate = buildCurrentUserAccessPredicate()
                    val combinedAccess = OrPredicate.of(readableDocPredicates + accessPredicate)
                    return AndPredicate.of(predicate, combinedAccess)
                }
            }
        }

        val accessPredicate = buildCurrentUserAccessPredicate()
        return if (predicate is VoidPredicate || topLevelConjuncts.isEmpty()) {
            accessPredicate
        } else {
            AndPredicate.of(predicate, accessPredicate)
        }
    }

    fun filterReadableTasks(tasks: List<ProcTaskDto>): List<ProcTaskDto> {
        if (tasks.isEmpty()) {
            return emptyList()
        }
        if (AuthContext.isRunAsSystemOrAdmin()) {
            return tasks
        }
        val currentUser = AuthContext.getCurrentUser()
        if (currentUser.isBlank()) {
            return emptyList()
        }

        val allowedIds = HashSet<String>()
        val activeTasks = mutableListOf<ProcTaskDto>()
        val historicTasks = mutableListOf<ProcTaskDto>()
        for (task in tasks) {
            if (task.historic) {
                historicTasks.add(task)
            } else {
                activeTasks.add(task)
            }
        }

        if (activeTasks.isNotEmpty()) {
            allowedIds.addAll(taskActorsUtils.filterDirectActorOrDelegate(activeTasks))
        }

        if (historicTasks.isNotEmpty()) {
            val currentUserRef = authoritiesApi.getAuthorityRef(currentUser)
            for (task in historicTasks) {
                if (task.completedBy == currentUser || (task.assignee.isNotEmpty() && task.assignee == currentUserRef)) {
                    allowedIds.add(task.id)
                }
            }
        }

        val remaining = tasks.filter { it.id !in allowedIds }
        if (remaining.isNotEmpty()) {
            val docRefs = remaining.flatMap { task ->
                listOfNotNull(
                    task.documentRef.takeIf { it.isNotEmpty() },
                    task.mainDocumentRef?.takeIf { it.isNotEmpty() }
                )
            }.distinct()

            val docReadPerms = if (docRefs.isNotEmpty()) {
                hasDocumentReadPermission(docRefs)
            } else {
                emptyMap()
            }

            val stillRemaining = mutableListOf<ProcTaskDto>()
            for (task in remaining) {
                val mainDocRef = task.mainDocumentRef
                val canReadDoc = (task.documentRef.isNotEmpty() && docReadPerms[task.documentRef] == true) ||
                    (mainDocRef != null && mainDocRef.isNotEmpty() && docReadPerms[mainDocRef] == true)
                if (canReadDoc) {
                    allowedIds.add(task.id)
                } else {
                    stillRemaining.add(task)
                }
            }

            if (stillRemaining.isNotEmpty()) {
                val subordinates = getAllSubordinates(ATT_CURRENT_USER_WITH_AUTH)
                if (subordinates.isNotEmpty()) {
                    for (task in stillRemaining) {
                        if (isSubordinateTask(task, subordinates)) {
                            allowedIds.add(task.id)
                        }
                    }
                }
            }
        }

        return tasks.filter { it.id in allowedIds }
    }

    fun getAllSubordinates(manager: String): Set<String> {
        val rootRef = resolveManagerRef(manager) ?: return emptySet()

        val results = LinkedHashSet<String>()
        val visited = HashSet<String>()
        visited.add(rootRef.getLocalId())

        var frontier = listOf(rootRef)
        while (frontier.isNotEmpty() && results.size < MAX_SUBORDINATES) {
            val nextFrontier = mutableListOf<EntityRef>()
            for (batch in frontier.chunked(SUBORDINATES_MANAGER_BATCH_SIZE)) {
                val budget = MAX_SUBORDINATES - results.size
                if (budget <= 0) {
                    return results
                }
                val (subordinates, failed) = querySubordinatesByManagers(batch, budget)
                for (sub in subordinates) {
                    if (sub.isNotBlank() && visited.add(sub)) {
                        results.add(sub)
                        if (results.size >= MAX_SUBORDINATES) {
                            log.warn { "Subordinates limit ($MAX_SUBORDINATES) reached for manager $rootRef" }
                            return results
                        }
                        nextFrontier.add(authoritiesApi.getPersonRef(sub))
                    }
                }
                if (failed) {
                    return results
                }
            }
            frontier = nextFrontier
        }

        return results
    }

    fun hasDocumentReadPermission(documentRefs: Collection<EntityRef>): Map<EntityRef, Boolean> {
        val distinctRefs = documentRefs.filter { it.isNotEmpty() }.distinct()
        if (distinctRefs.isEmpty()) {
            return emptyMap()
        }
        if (AuthContext.isRunAsSystemOrAdmin()) {
            return distinctRefs.associateWith { true }
        }
        if (AuthContext.getCurrentUser().isBlank()) {
            return distinctRefs.associateWith { false }
        }

        val result = HashMap<EntityRef, Boolean>(distinctRefs.size)
        val groupedBySource = distinctRefs.groupBy { it.getAppName() to it.getSourceId() }

        for ((sourceKey, refsInSource) in groupedBySource) {
            val appName = sourceKey.first
            for (batch in refsInSource.chunked(DOC_PERM_BATCH_SIZE)) {
                checkBatchDocumentReadPermissions(batch, appName, result)
            }
        }

        return result
    }

    private fun checkBatchDocumentReadPermissions(
        batch: List<EntityRef>,
        batchAppName: String,
        result: MutableMap<EntityRef, Boolean>
    ) {
        try {
            val attsList = recordsService.getAtts(
                batch,
                mapOf(READ_PERMISSION_ATT to READ_PERMISSION_ATT)
            )
            val permByRef = HashMap<EntityRef, Boolean>(attsList.size * 2)
            for (atts in attsList) {
                val recId = atts.getId()
                if (recId.isNotEmpty()) {
                    val hasRead = atts.getAtt(READ_PERMISSION_ATT).asBoolean()
                    permByRef[recId] = hasRead
                    if (recId.getAppName().isEmpty() && batchAppName.isNotEmpty()) {
                        permByRef[recId.withAppName(batchAppName)] = hasRead
                    }
                }
            }
            for (ref in batch) {
                result[ref] = permByRef[ref] == true
            }
        } catch (e: Exception) {
            log.warn(e) { "Failed to batch check read permissions for ${batch.size} document(s)" }
            if (batch.size in 2..MAX_DOC_PERM_INDIVIDUAL_FALLBACK) {
                for (ref in batch) {
                    result[ref] = try {
                        recordsService.getAtt(ref, READ_PERMISSION_ATT).asBoolean()
                    } catch (ex: Exception) {
                        log.warn(ex) { "Failed to check read permission for document $ref" }
                        false
                    }
                }
            } else {
                for (ref in batch) {
                    result[ref] = false
                }
            }
        }
    }

    private fun buildCurrentUserAccessPredicate(): Predicate {
        val currentUser = AuthContext.getCurrentUser()
        if (currentUser.isBlank()) {
            return Predicates.alwaysFalse()
        }
        val selfPredicate = Predicates.eq(ATT_ACTOR, ATT_CURRENT_USER_WITH_AUTH)
        val subordinates = getAllSubordinates(ATT_CURRENT_USER_WITH_AUTH)
        return if (subordinates.isNotEmpty()) {
            OrPredicate.of(
                selfPredicate,
                Predicates.inVals(ATT_ACTOR, subordinates.toList())
            )
        } else {
            selfPredicate
        }
    }

    private fun isSubordinateTask(
        task: ProcTaskDto,
        subordinates: Set<String>
    ): Boolean {
        if (task.historic) {
            if (task.completedBy != null && task.completedBy in subordinates) {
                return true
            }
            return task.assignee.isNotEmpty() && authoritiesApi.getAuthorityName(task.assignee) in subordinates
        }
        return if (task.assignee.isNotEmpty()) {
            authoritiesApi.getAuthorityName(task.assignee) in subordinates
        } else {
            task.candidateUsers.any { authoritiesApi.getAuthorityName(it) in subordinates }
        }
    }

    private fun extractTopLevelAndPredicates(predicate: Predicate): List<Predicate> {
        return when (predicate) {
            is AndPredicate -> predicate.getPredicates().flatMap { extractTopLevelAndPredicates(it) }
            is VoidPredicate -> emptyList()
            else -> listOf(predicate)
        }
    }

    private fun isScopedToCurrentUserOrSubordinates(
        topLevelConjuncts: List<Predicate>,
        currentUser: String
    ): Boolean {
        val currentPersonRefStr = authoritiesApi.getPersonRef(currentUser).toString()
        return topLevelConjuncts.any { pred ->
            if (pred !is ValuePredicate || pred.getType() != ValuePredicate.Type.EQ || !pred.getValue().isTextual()) {
                return@any false
            }
            val valueText = pred.getValue().asText()
            when (pred.getAttribute()) {
                ATT_ACTOR -> valueText == ATT_CURRENT_USER_WITH_AUTH || valueText == currentUser
                ATT_ACTOR_MANAGER ->
                    valueText == ATT_CURRENT_USER_WITH_AUTH ||
                        valueText == currentUser ||
                        valueText == currentPersonRefStr

                ATT_ASSIGNEE -> valueText == ATT_CURRENT_USER || valueText == currentUser
                else -> false
            }
        }
    }

    private data class DocumentConjunct(
        val attribute: String,
        val refs: List<EntityRef>
    )

    private fun extractTopLevelDocumentConjuncts(topLevelConjuncts: List<Predicate>): List<DocumentConjunct> {
        val result = mutableListOf<DocumentConjunct>()
        for (pred in topLevelConjuncts) {
            if (pred !is ValuePredicate) {
                continue
            }
            val att = pred.getAttribute()
            if (att != ATT_DOCUMENT && att != ATT_MAIN_DOCUMENT_REF) {
                continue
            }
            val refs = when (pred.getType()) {
                ValuePredicate.Type.EQ -> {
                    val value = pred.getValue()
                    val rawText = if (value.isTextual()) value.asText() else ""
                    if (isValidCanonicalDocRef(rawText)) {
                        listOf(EntityRef.valueOf(rawText))
                    } else {
                        emptyList()
                    }
                }

                ValuePredicate.Type.IN -> {
                    val value = pred.getValue()
                    if (value.isArray() && value.size() > 0) {
                        val parsed = mutableListOf<EntityRef>()
                        var valid = true
                        for (element in value) {
                            if (!element.isTextual()) {
                                valid = false
                                break
                            }
                            val rawText = element.asText()
                            if (!isValidCanonicalDocRef(rawText)) {
                                valid = false
                                break
                            }
                            parsed.add(EntityRef.valueOf(rawText))
                        }
                        if (valid) parsed else emptyList()
                    } else {
                        emptyList()
                    }
                }

                else -> emptyList()
            }
            if (refs.isNotEmpty()) {
                result.add(DocumentConjunct(att, refs))
            }
        }
        return result
    }

    private fun isValidCanonicalDocRef(rawText: String): Boolean {
        if (rawText.isBlank() || rawText == ATT_CURRENT_USER_WITH_AUTH || rawText == ATT_CURRENT_USER) {
            return false
        }
        val ref = EntityRef.valueOf(rawText)
        return ref.isNotEmpty() && ref.toString() == rawText
    }

    private fun resolveManagerRef(manager: String): EntityRef? {
        if (manager == ATT_CURRENT_USER_WITH_AUTH) {
            val currentUser = AuthContext.getCurrentUser()
            if (currentUser.isBlank()) {
                return null
            }
            return authoritiesApi.getPersonRef(currentUser)
        }
        if (manager.isBlank()) {
            return null
        }
        val ref = EntityRef.valueOf(manager)
        if (ref.isEmpty()) {
            return null
        }
        return if (ref.getAppName().isBlank() && ref.getSourceId().isBlank()) {
            authoritiesApi.getPersonRef(ref.getLocalId())
        } else {
            ref
        }
    }

    private fun querySubordinatesByManagers(managers: List<EntityRef>, budget: Int): Pair<List<String>, Boolean> {
        if (managers.isEmpty() || budget <= 0) {
            return emptyList<String>() to false
        }
        val predicate = if (managers.size == 1) {
            Predicates.eq("manager", managers.first())
        } else {
            Predicates.inVals("manager", managers)
        }
        val collected = LinkedHashSet<String>()
        var skipCount = 0
        var failed = false
        try {
            while (collected.size < budget) {
                val res = recordsService.query(
                    RecordsQuery.create {
                        withSourceId(PERSON_SOURCE_ID)
                        withLanguage(PredicateService.LANGUAGE_PREDICATE)
                        withQuery(predicate)
                        withSortBy(SortBy("id", true))
                        withSkipCount(skipCount)
                        withMaxItems(SUBORDINATES_PAGE_SIZE)
                    }
                )
                val rawRecords = res.getRecords()
                if (rawRecords.isEmpty()) {
                    break
                }
                val pageIds = rawRecords.map { it.getLocalId() }.filter { it.isNotBlank() }
                val sizeBefore = collected.size
                collected.addAll(pageIds)
                skipCount += rawRecords.size
                if (rawRecords.size < SUBORDINATES_PAGE_SIZE || collected.size == sizeBefore) {
                    break
                }
            }
        } catch (e: Exception) {
            log.warn(e) { "Failed to query subordinates for managers $managers" }
            failed = true
        }
        return collected.toList() to failed
    }
}
