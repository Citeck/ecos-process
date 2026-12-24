package ru.citeck.ecos.process.domain.dmn.api.records

import org.camunda.bpm.engine.RepositoryService
import org.camunda.bpm.engine.repository.DecisionDefinition
import org.springframework.stereotype.Component
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.model.lib.workspace.IdInWs
import ru.citeck.ecos.model.lib.workspace.WorkspaceService
import ru.citeck.ecos.process.domain.bpmn.api.records.EmptyIdentifiableRecord
import ru.citeck.ecos.process.domain.bpmn.api.records.IdentifiableRecord
import ru.citeck.ecos.process.domain.bpmn.api.records.sortByIds
import ru.citeck.ecos.process.domain.bpmn.engine.camunda.services.CamundaMyBatisExtension
import ru.citeck.ecos.process.domain.bpmn.engine.camunda.services.DmnDecisionResourceCount
import ru.citeck.ecos.process.domain.bpmn.utils.ProcUtils
import ru.citeck.ecos.records3.record.atts.schema.annotation.AttName
import ru.citeck.ecos.records3.record.dao.AbstractRecordsDao
import ru.citeck.ecos.records3.record.dao.atts.RecordsAttsDao
import ru.citeck.ecos.records3.record.dao.query.RecordsQueryDao
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.records3.record.dao.query.dto.res.RecsQueryRes
import ru.citeck.ecos.webapp.api.constants.AppName
import ru.citeck.ecos.webapp.api.entity.EntityRef

@Component
class DmnDecisionRecords(
    private val camundaRepositoryService: RepositoryService,
    private val camundaMyBatisExtension: CamundaMyBatisExtension,
    private val workspaceService: WorkspaceService
) : AbstractRecordsDao(),
    RecordsQueryDao,
    RecordsAttsDao {

    companion object {
        const val ID = "dmn-decision"

        private const val DEFAULT_RESOURCE_PERMISSION_BATCH_SIZE = 100
        private const val DEFAULT_IN_CLAUSE_LIMIT = 500
        private const val DEFAULT_FALLBACK_PAGE_SIZE = 500
    }

    internal var resourcePermissionBatchSize: Int = DEFAULT_RESOURCE_PERMISSION_BATCH_SIZE
    internal var inClauseLimit: Int = DEFAULT_IN_CLAUSE_LIMIT
    internal var fallbackPageSize: Int = DEFAULT_FALLBACK_PAGE_SIZE

    override fun getId(): String {
        return ID
    }

    override fun queryRecords(recsQuery: RecordsQuery): RecsQueryRes<EntityRef> {
        val availableWorkspaces = workspaceService.getAvailableWorkspacesToQuery(
            AuthContext.getCurrentRunAsAuth(),
            recsQuery.workspaces
        ) ?: return RecsQueryRes()

        val filterByWorkspaces = availableWorkspaces.isNotEmpty()
        val allowedWsSysIds = if (filterByWorkspaces) {
            availableWorkspaces.mapNotNullTo(LinkedHashSet()) { ws ->
                if (workspaceService.isWorkspaceWithGlobalEntities(ws)) {
                    ""
                } else {
                    workspaceService.getWorkspaceSystemId(ws).takeIf { it.isNotBlank() }
                }
            }.also {
                if (it.isEmpty()) {
                    return RecsQueryRes()
                }
            }.toList()
        } else {
            emptyList()
        }

        val skipCount = recsQuery.page.skipCount.coerceAtLeast(0)
        val maxItems = recsQuery.page.maxItems

        if (AuthContext.isRunAsSystem()) {
            return queryForSystem(allowedWsSysIds, skipCount, maxItems)
        }

        return queryForNonSystem(allowedWsSysIds, skipCount, maxItems)
    }

    override fun getRecordsAtts(recordIds: List<String>): List<Any?> {
        if (recordIds.isEmpty()) {
            return emptyList()
        }

        val nonBlankIds = recordIds.filter { it.isNotBlank() }.distinct()
        if (nonBlankIds.isEmpty()) {
            return List(recordIds.size) { null }
        }

        val decisions = camundaRepositoryService
            .createDecisionDefinitionQuery()
            .decisionDefinitionIdIn(*nonBlankIds.toTypedArray())
            .list()

        if (decisions.isEmpty()) {
            return List(recordIds.size) { null }
        }

        if (AuthContext.isRunAsSystem()) {
            return decisions
                .map { it.toDecisionRecord() }
                .sortByIds(recordIds)
        }

        val uniqueDefRefs = decisions.mapNotNullTo(LinkedHashSet()) { decision ->
            decision.toDmnDefRef().takeIf { EntityRef.isNotEmpty(it) }
        }.toList()
        val readableDefRefs = resolveReadableDmnDefRefs(uniqueDefRefs)

        return decisions
            .map<DecisionDefinition, IdentifiableRecord> { decision ->
                val defRef = decision.toDmnDefRef()
                if (EntityRef.isNotEmpty(defRef) && defRef in readableDefRefs) {
                    decision.toDecisionRecord()
                } else {
                    EmptyIdentifiableRecord(decision.id)
                }
            }
            .sortByIds(recordIds)
    }

    private fun queryForSystem(
        allowedWsSysIds: List<String>,
        skipCount: Int,
        maxItems: Int
    ): RecsQueryRes<EntityRef> {
        val totalCount = camundaMyBatisExtension.getCountOfDmnDecisionsByWsSysId(allowedWsSysIds)
        if (totalCount == 0L || maxItems == 0 || skipCount.toLong() >= totalCount) {
            return buildQueryRes(emptyList(), totalCount, skipCount, maxItems)
        }

        val decisionIds = fetchBoundedDecisionIds(
            workspacesSysId = allowedWsSysIds,
            skipCount = skipCount,
            maxItems = maxItems
        )
        return buildQueryRes(decisionIds, totalCount, skipCount, maxItems)
    }

    private fun queryForNonSystem(
        allowedWsSysIds: List<String>,
        skipCount: Int,
        maxItems: Int
    ): RecsQueryRes<EntityRef> {
        val batchSize = resourcePermissionBatchSize.coerceAtLeast(1)
        val authorizedResourceNames = LinkedHashSet<String>()
        var totalCount = 0L

        var resourceOffset = 0
        while (true) {
            val batch = camundaMyBatisExtension.getDmnDecisionResourceCountsByWsSysId(
                workspacesSysId = allowedWsSysIds,
                offset = resourceOffset,
                limit = batchSize
            )
            if (batch.isEmpty()) {
                break
            }

            val refToRows = LinkedHashMap<EntityRef, MutableList<DmnDecisionResourceCount>>()
            for (row in batch) {
                val resName = row.resourceName ?: continue
                val defRef = resolveDmnDefRef(resName)
                if (EntityRef.isNotEmpty(defRef)) {
                    refToRows.computeIfAbsent(defRef) { ArrayList(1) }.add(row)
                }
            }

            if (refToRows.isNotEmpty()) {
                val readableRefs = resolveReadableDmnDefRefs(refToRows.keys.toList())
                for ((defRef, rows) in refToRows) {
                    if (defRef in readableRefs) {
                        for (row in rows) {
                            authorizedResourceNames.add(row.resourceName!!)
                            totalCount += row.defCount
                        }
                    }
                }
            }

            if (batch.size < batchSize) {
                break
            }
            resourceOffset += batch.size
        }

        if (totalCount == 0L || authorizedResourceNames.isEmpty() || maxItems == 0 || skipCount.toLong() >= totalCount) {
            return buildQueryRes(emptyList(), totalCount, skipCount, maxItems)
        }

        val clauseLimit = inClauseLimit.coerceAtLeast(0)
        val decisionIds = if (authorizedResourceNames.size <= clauseLimit) {
            fetchBoundedDecisionIds(
                workspacesSysId = allowedWsSysIds,
                includedResourceNames = authorizedResourceNames.toList(),
                skipCount = skipCount,
                maxItems = maxItems
            )
        } else {
            fetchBoundedDecisionIdsByStreamingFallback(
                workspacesSysId = allowedWsSysIds,
                authorizedResourceNames = authorizedResourceNames,
                skipCount = skipCount,
                maxItems = maxItems
            )
        }

        return buildQueryRes(decisionIds, totalCount, skipCount, maxItems)
    }

    private fun fetchBoundedDecisionIds(
        workspacesSysId: List<String>,
        includedResourceNames: List<String> = emptyList(),
        skipCount: Int,
        maxItems: Int
    ): List<String> {
        if (maxItems == 0) {
            return emptyList()
        }
        if (maxItems > 0) {
            return camundaMyBatisExtension.getDmnDecisionIdsByWsSysId(
                workspacesSysId = workspacesSysId,
                includedResourceNames = includedResourceNames,
                skipCount = skipCount,
                maxItems = maxItems
            )
        }

        val pageSize = fallbackPageSize.coerceAtLeast(1)
        val collected = ArrayList<String>()
        var offset = skipCount
        while (true) {
            val page = camundaMyBatisExtension.getDmnDecisionIdsByWsSysId(
                workspacesSysId = workspacesSysId,
                includedResourceNames = includedResourceNames,
                skipCount = offset,
                maxItems = pageSize
            )
            if (page.isEmpty()) {
                break
            }
            collected.addAll(page)
            if (page.size < pageSize) {
                break
            }
            offset += page.size
        }
        return collected
    }

    private fun fetchBoundedDecisionIdsByStreamingFallback(
        workspacesSysId: List<String>,
        authorizedResourceNames: Set<String>,
        skipCount: Int,
        maxItems: Int
    ): List<String> {
        if (maxItems == 0 || authorizedResourceNames.isEmpty()) {
            return emptyList()
        }

        val pageSize = fallbackPageSize.coerceAtLeast(1)
        val collected = ArrayList<String>()
        var matchedCount = 0
        var offset = 0
        while (true) {
            val page = camundaMyBatisExtension.getDmnDecisionIdAndResourcesByWsSysId(
                workspacesSysId = workspacesSysId,
                offset = offset,
                limit = pageSize
            )
            if (page.isEmpty()) {
                break
            }
            for (row in page) {
                val resName = row.resourceName
                if (resName != null && resName in authorizedResourceNames) {
                    if (matchedCount >= skipCount) {
                        collected.add(row.id)
                        if (maxItems > 0 && collected.size >= maxItems) {
                            return collected
                        }
                    }
                    matchedCount++
                }
            }
            if (page.size < pageSize) {
                break
            }
            offset += page.size
        }
        return collected
    }

    private fun buildQueryRes(
        decisionIds: List<String>,
        totalCount: Long,
        skipCount: Int,
        maxItems: Int
    ): RecsQueryRes<EntityRef> {
        val result = RecsQueryRes<EntityRef>()
        result.setRecords(decisionIds.map { EntityRef.create(AppName.EPROC, ID, it) })
        result.setTotalCount(totalCount)
        result.setHasMore(
            if (maxItems < 0) {
                false
            } else {
                totalCount > skipCount.toLong() + maxItems.toLong()
            }
        )
        return result
    }

    private fun resolveReadableDmnDefRefs(uniqueDefRefs: List<EntityRef>): Set<EntityRef> {
        if (uniqueDefRefs.isEmpty()) {
            return emptySet()
        }

        val batchSize = resourcePermissionBatchSize.coerceAtLeast(1)
        val readable = HashSet<EntityRef>()
        var start = 0
        while (start < uniqueDefRefs.size) {
            val end = minOf(start + batchSize, uniqueDefRefs.size)
            val batchRefs = uniqueDefRefs.subList(start, end)
            val permResults = recordsService.getAtts(batchRefs, DmnDefReadPerms::class.java)
            for (i in batchRefs.indices) {
                if (i < permResults.size && permResults[i].hasRead) {
                    readable.add(batchRefs[i])
                }
            }
            start = end
        }
        return readable
    }

    private fun DecisionDefinition.toDmnDefRef(): EntityRef {
        return resolveDmnDefRef(resourceName)
    }

    private fun resolveDmnDefRef(rawResourceName: String?): EntityRef {
        if (rawResourceName.isNullOrBlank() || !rawResourceName.endsWith(DMN_RESOURCE_NAME_POSTFIX)) {
            return EntityRef.EMPTY
        }
        val withoutSuffix = rawResourceName.removeSuffix(DMN_RESOURCE_NAME_POSTFIX)
        if (withoutSuffix.isBlank()) {
            return EntityRef.EMPTY
        }
        val localId = if (withoutSuffix.contains(ProcUtils.PROC_KEY_WS_DELIM)) {
            val wsSysId = withoutSuffix.substringBefore(ProcUtils.PROC_KEY_WS_DELIM)
            val defId = withoutSuffix.substringAfter(ProcUtils.PROC_KEY_WS_DELIM)
            if (wsSysId.isBlank() ||
                defId.isBlank() ||
                wsSysId.contains(IdInWs.WS_DELIM) ||
                wsSysId.contains('$')
            ) {
                return EntityRef.EMPTY
            }
            val candidateLocalId = "$wsSysId${IdInWs.WS_DELIM}$defId"
            val idInWs = workspaceService.convertToIdInWs(candidateLocalId)
            if (idInWs.workspace.isBlank() ||
                workspaceService.isWorkspaceWithGlobalEntities(idInWs.workspace) ||
                idInWs.id != defId
            ) {
                return EntityRef.EMPTY
            }
            candidateLocalId
        } else {
            val idInWs = workspaceService.convertToIdInWs(withoutSuffix)
            if (idInWs.workspace.isNotBlank()) {
                return EntityRef.EMPTY
            }
            withoutSuffix
        }
        return EntityRef.create(AppName.EPROC, DMN_DEF_RECORDS_SOURCE_ID, localId)
    }

    private fun DecisionDefinition.toDecisionRecord() = DecisionRecord(
        id = id,
        key = key,
        definition = toDmnDefRef(),
        version = version,
        name = name
    )

    private class DmnDefReadPerms {
        @AttName("permissions._has.read?bool!")
        var hasRead: Boolean = false
    }

    private inner class DecisionRecord(
        val id: String,
        val key: String? = "",
        val definition: EntityRef = EntityRef.EMPTY,
        val version: Int,
        val name: String? = ""
    ) : IdentifiableRecord {

        override fun getIdentificator(): String {
            return id
        }
    }
}
