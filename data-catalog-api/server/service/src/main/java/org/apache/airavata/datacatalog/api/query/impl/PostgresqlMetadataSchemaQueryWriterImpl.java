package org.apache.airavata.datacatalog.api.query.impl;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.airavata.datacatalog.api.Permission;
import org.apache.airavata.datacatalog.api.model.MetadataSchemaEntity;
import org.apache.airavata.datacatalog.api.model.MetadataSchemaFieldEntity;
import org.apache.airavata.datacatalog.api.model.UserEntity;
import org.apache.airavata.datacatalog.api.query.MetadataSchemaQueryWriter;
import org.apache.calcite.sql.SqlBasicCall;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.dialect.PostgresqlSqlDialect;
import org.springframework.stereotype.Component;

@Component
public class PostgresqlMetadataSchemaQueryWriterImpl implements MetadataSchemaQueryWriter {

    private static final class MetadataSchemaFieldFilterRewriter {

        final Collection<MetadataSchemaEntity> metadataSchemas;
        final Map<String, String> tableAliases;

        MetadataSchemaFieldFilterRewriter(Collection<MetadataSchemaEntity> metadataSchemas,
                Map<String, String> tableAliases) {
            this.metadataSchemas = metadataSchemas;
            this.tableAliases = tableAliases;
        }

        MetadataSchemaFieldEntity resolveMetadataSchemaField(SqlIdentifier sqlIdentifier) {

            MetadataSchemaEntity metadataSchema = null;
            String fieldName = null;
            if (sqlIdentifier.names.size() == 2) {
                String tableName = sqlIdentifier.names.get(0);
                metadataSchema = resolveMetadataSchema(tableName);
                fieldName = sqlIdentifier.names.get(1);
            } else if (sqlIdentifier.names.size() == 1) {
                // TODO: just pick the first one, but in general we would need
                // to look through all of the metadata schemas to find the one
                // that this field belongs to
                metadataSchema = this.metadataSchemas.iterator().next();
                fieldName = sqlIdentifier.names.get(0);
            } else {
                throw new RuntimeException("Unexpected sqlIdentifier: " + sqlIdentifier);
            }

            for (MetadataSchemaFieldEntity metadataSchemaField : metadataSchema.getMetadataSchemaFields()) {
                if (metadataSchemaField.getFieldName().equals(fieldName)) {
                    return metadataSchemaField;
                }
            }
            // If none matched, must not be a metadata schema field
            return null;
        }

        MetadataSchemaEntity resolveMetadataSchema(String tableOrAliasName) {
            String tableName = tableOrAliasName;
            if (this.tableAliases.containsKey(tableOrAliasName)) {
                tableName = this.tableAliases.get(tableOrAliasName);
            }
            return findMetadataSchema(tableName);
        }

        MetadataSchemaEntity findMetadataSchema(String schemaName) {
            for (MetadataSchemaEntity metadataSchema : this.metadataSchemas) {
                if (metadataSchema.getSchemaName().equals(schemaName)) {
                    return metadataSchema;
                }
            }
            return null;
        }

        String rewrite(SqlNode node) {
            if (node instanceof SqlCall call) {
                List<SqlNode> operands = call.getOperandList();
                if (call.getKind() == SqlKind.AND || call.getKind() == SqlKind.OR) {
                    return operands.stream().map(this::rewrite)
                            .collect(Collectors.joining(" " + call.getKind().sql + " ", "(", ")"));
                }
                if (call.getKind() == SqlKind.NOT) {
                    return "NOT (" + rewrite(operands.get(0)) + ")";
                }
                // TODO: this assumes that there would only ever be one metadata schema field
                // and that it comes first and the second operand is a literal
                if (operands.size() == 2 && withoutCast(operands.get(0)) instanceof SqlIdentifier identifier) {
                    MetadataSchemaFieldEntity field = resolveMetadataSchemaField(identifier);
                    if (field != null) {
                        return rewriteFieldComparison(call, identifier, field);
                    }
                }
            }
            return node.toSqlString(PostgresqlSqlDialect.DEFAULT).getSql();
        }

        private static String rewriteFieldComparison(SqlCall call, SqlIdentifier identifier,
                MetadataSchemaFieldEntity field) {
            String operator = call.getKind() == SqlKind.EQUALS ? "==" : call.getKind().sql;
            String value = withoutCast(call.getOperandList().get(1)).toSqlString(new PostgresqlSqlDialect(
                    PostgresqlSqlDialect.DEFAULT_CONTEXT.withLiteralQuoteString("\""))).getSql();
            String jsonPath = field.getJsonPath() + " " + operator + " " + value;
            // TODO: assuming an alias
            return identifier.names.get(0) + ".metadata @@ '" + jsonPath.replace("'", "''") + "'";
        }

        // Calcite's validator casts operands to a common type, which a jsonpath cannot hold
        private static SqlNode withoutCast(SqlNode node) {
            return node.getKind() == SqlKind.CAST ? ((SqlCall) node).operand(0) : node;
        }
    }

    @Override
    public String rewriteQuery(UserEntity userEntity, SqlNode sqlNode, Collection<MetadataSchemaEntity> metadataSchemas,
                               Map<String, String> tableAliases) {
        return writeCommonTableExpressions(userEntity, metadataSchemas) + buildSelectStatement(sqlNode, metadataSchemas, tableAliases);
    }

    private String buildSelectStatement(SqlNode sqlNode, Collection<MetadataSchemaEntity> metadataSchemas,
                                        Map<String, String> tableAliases) {
        StringBuilder sb = new StringBuilder();
        if (sqlNode instanceof SqlSelect) {
            sb.append(" SELECT * FROM ");
            sb.append(((SqlSelect) sqlNode).getFrom().toSqlString(PostgresqlSqlDialect.DEFAULT));
            if (((SqlSelect) sqlNode).getWhere() != null) {
                sb.append(" WHERE ");
                sb.append(rewriteWhereClauseFilters(sqlNode, metadataSchemas, tableAliases));
            }
            sb.append(" ORDER BY data_product_id DESC ");
        } else if (sqlNode instanceof SqlBasicCall unionNode &&
                ((SqlBasicCall) sqlNode).getOperator().getKind() == SqlKind.UNION) {

            for (int i = 0; i < unionNode.getOperandList().size(); i++) {
                if (i > 0) {
                    sb.append(unionNode.getOperator().getName());
                }
                sb.append(buildSelectStatement(unionNode.getOperandList().get(i), metadataSchemas, tableAliases));
            }
        }
        return sb.toString();
    }

    private String rewriteWhereClauseFilters(SqlNode sqlNode, Collection<MetadataSchemaEntity> metadataSchemas,
            Map<String, String> tableAliases) {
        MetadataSchemaFieldFilterRewriter filterRewriter = new MetadataSchemaFieldFilterRewriter(metadataSchemas,
                tableAliases);
        return filterRewriter.rewrite(((SqlSelect) sqlNode).getWhere());
    }

    String writeCommonTableExpressions(UserEntity userEntity, Collection<MetadataSchemaEntity> metadataSchemas) {
        StringBuilder sb = new StringBuilder();
        List<String> ctes = new ArrayList<>();
        long userDbId = userEntity.getUserId(); // userEntity -> user -> getUserId()
        List<String> groupIds = userEntity.getGroupIds();
        // Direct shares and those of the user's groups. Unlike the sharing view, children of a shared data product are not
        // included; the view's recursive query is too slow.
        StringBuilder unionCte = new StringBuilder();
        unionCte.append("user_group_union AS (");

        unionCte.append(" SELECT sus.data_product_id FROM simple_user_sharing sus")
                .append(" JOIN simple_user su ON su.simple_user_id = sus.simple_user_id")
                .append(" WHERE su.user_id = ")
                .append(userDbId)
                .append(" AND sus.permission_id IN ('")
                .append(Permission.OWNER.name())
                .append("','")
                .append(Permission.READ.name())
                .append("')");

        if (groupIds != null && !groupIds.isEmpty()) {
            unionCte.append(" UNION SELECT sgs.data_product_id ")
                    .append(" FROM simple_group_sharing sgs ")
                    .append(" JOIN simple_group g ON g.simple_group_id = sgs.simple_group_id ")
                    .append(" WHERE sgs.permission_id IN ('READ') ")
                    .append("   AND g.external_id IN (");
            for (int i = 0; i < groupIds.size(); i++) {
                if (i > 0) unionCte.append(",");
                unionCte.append("'").append(groupIds.get(i).replace("'", "''")).append("'");
            }
            unionCte.append(")");
        }
        unionCte.append(")"); // end of user_group_union

        ctes.add(unionCte.toString());
        for (MetadataSchemaEntity metadataSchema : metadataSchemas) {
            String cteForSchema = writeCommonTableExpression(userEntity, metadataSchema);
            ctes.add(cteForSchema);
        }
        sb.append("WITH ");
        sb.append(String.join(", ", ctes));
        return sb.toString();
    }

    String writeCommonTableExpression(UserEntity userEntity, MetadataSchemaEntity metadataSchemaEntity) {

        StringBuilder sb = new StringBuilder();
        sb.append(metadataSchemaEntity.getSchemaName());
        sb.append(" AS (");
        sb.append(
                "select dp_.data_product_id, dp_.parent_data_product_id, dp_.external_id, dp_.name, dp_.metadata, dp_.owner_id ");
        // for (MetadataSchemaFieldEntity field :
        // metadataSchemaEntity.getMetadataSchemaFields()) {
        // TODO: include each field as well?
        // }
        sb.append("from data_product dp_ ");
        sb.append("inner join data_product_metadata_schema dpms_ on dpms_.data_product_id = dp_.data_product_id ");
        sb.append("inner join metadata_schema ms_ on ms_.metadata_schema_id = dpms_.metadata_schema_id ");
        sb.append("   WHERE dp_.data_product_id IN (SELECT data_product_id FROM user_group_union)");
        sb.append("     AND ms_.metadata_schema_id = ");
        sb.append(metadataSchemaEntity.getMetadataSchemaId());
        sb.append(")");
        return sb.toString();
    }
}
