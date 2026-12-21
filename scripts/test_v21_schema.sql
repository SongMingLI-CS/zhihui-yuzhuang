-- V21: disposable PostgreSQL lab only, after Flyway migrate and validate.
-- Require the caller to open a read-only transaction. Never modify a database here.
DO $v21$
DECLARE
    valid boolean;
BEGIN
    IF current_setting('transaction_read_only') <> 'on'
       OR current_database() !~ '^fixture_yz_[0-9a-f]{12,24}$'
       OR inet_server_addr() IS DISTINCT FROM inet '127.0.0.1'
    THEN
        RAISE EXCEPTION 'V21 requires a read-only local fixture session' USING ERRCODE = 'P2100';
    END IF;
    PERFORM pg_catalog.set_config('search_path', 'pg_catalog', true);
    SELECT count(*) = 10
       AND array_agg(version::text ORDER BY installed_rank) =
           ARRAY['1','2','3','4','5','6','7','8','9','10']
       AND bool_and(type = 'SQL' AND success AND checksum IS NOT NULL)
      INTO valid FROM public.flyway_schema_history;
    IF valid IS NOT TRUE THEN
        RAISE EXCEPTION 'Unexpected Flyway history for V10' USING ERRCODE = 'P2101';
    END IF;

    -- Relation kinds plus named columns. No business records are selected.
    IF EXISTS (
        SELECT 1
          FROM (VALUES
            ('t_user', 'r', 'security_revision'),
            ('v_active_session', 'v', 'user_id tenant_id role security_revision must_change_password username'),
            ('t_outbox_event', 'r', 'delivery_generation stream_id published_at next_attempt_at'),
            ('t_event_inbox', 'r', 'subscriber event_id tenant_id first_stream_id result processed_at'),
            ('t_event_quarantine', 'r', 'stream_name subscriber record_id reason attempts status'),
            ('t_event_redrive', 'r', 'event_id delivery_generation event_sha256 ticket reason'),
            ('t_order', 'r', 'tenant_id pay_channel pay_trade_no payment_expires_at_ms close_failure_count close_retry_after_ms'),
            ('t_revoked_session', 'r', 'fingerprint expires_at_epoch')
          ) spec(rel, kind, cols)
          CROSS JOIN LATERAL unnest(string_to_array(cols, ' ')) AS col(name)
         WHERE NOT EXISTS (
            SELECT 1 FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid
             WHERE c.relnamespace = 'public'::regnamespace AND c.relname = spec.rel
               AND c.relkind::text = spec.kind AND a.attname = col.name AND NOT a.attisdropped
         )
    ) THEN
        RAISE EXCEPTION 'Missing V7-V10 relation or column' USING ERRCODE = 'P2102';
    END IF;

    IF EXISTS (
        SELECT 1 FROM (VALUES
            ('t_order', 'payment_expires_at_ms', 'bigint', false),
            ('t_order', 'close_failure_count', 'integer', true),
            ('t_order', 'close_retry_after_ms', 'bigint', true),
            ('t_revoked_session', 'fingerprint', 'character varying(64)', true),
            ('t_revoked_session', 'expires_at_epoch', 'bigint', true)
          ) spec(rel, col, datatype, required)
         WHERE NOT EXISTS (
            SELECT 1 FROM pg_attribute a
             WHERE a.attrelid = to_regclass('public.' || spec.rel) AND a.attname = spec.col
               AND NOT a.attisdropped AND a.attnotnull = spec.required
               AND format_type(a.atttypid, a.atttypmod) = spec.datatype
         )
    ) THEN
        RAISE EXCEPTION 'V9-V10 column contract mismatch' USING ERRCODE = 'P2103';
    END IF;

    -- The original V7 view did more than expose six columns. Under the pinned
    -- pg_catalog search path both source tables must be qualified.
    IF btrim(regexp_replace(pg_get_viewdef('public.v_active_session'::regclass, true),
                           '[[:space:]]+', ' ', 'g')) IS DISTINCT FROM (
        'SELECT u.id AS user_id, u.username, u.tenant_id, u.role, u.security_revision, u.must_change_password '
        || 'FROM public.t_user u JOIN public.t_tenant t ON t.tenant_id::text = u.tenant_id::text '
        || 'WHERE u.status::text = ''ACTIVE''::text AND t.status::text = ''ACTIVE''::text;'
    ) THEN
        RAISE EXCEPTION 'Active session view differs from V7' USING ERRCODE = 'P2105';
    END IF;

    -- Compare both partial-index predicates as well as their ordered keys.
    IF EXISTS (
        SELECT 1 FROM (VALUES
            ('t_order','uk_order_channel_receipt','tenant_id pay_channel pay_trade_no',true,true,false),
            ('t_order','idx_order_close_due','payment_expires_at_ms id',false,true,false),
            ('t_revoked_session','t_revoked_session_pkey','fingerprint',true,false,true),
            ('t_revoked_session','idx_revoked_session_expiry','expires_at_epoch',false,false,false),
            ('t_event_inbox','t_event_inbox_pkey','subscriber event_id',true,false,true),
            ('t_event_quarantine','t_event_quarantine_pkey','stream_name subscriber record_id',true,false,true),
            ('t_event_redrive','t_event_redrive_pkey','event_id delivery_generation',true,false,true)
          ) spec(rel, idx, cols, expected_unique, partial, pk)
         WHERE NOT EXISTS (
            SELECT 1 FROM pg_index i
             WHERE i.indrelid = to_regclass('public.' || spec.rel)
               AND i.indexrelid = to_regclass('public.' || spec.idx)
               AND i.indisvalid AND i.indisready AND i.indislive
               AND i.indisunique = spec.expected_unique AND i.indisprimary = spec.pk
               AND (i.indpred IS NOT NULL) = spec.partial
               AND regexp_replace(pg_get_expr(i.indpred,i.indrelid,true),'[[:space:]]+', ' ', 'g')
                   IS NOT DISTINCT FROM CASE spec.idx
                       WHEN 'uk_order_channel_receipt' THEN 'pay_channel IS NOT NULL AND pay_trade_no IS NOT NULL'
                       WHEN 'idx_order_close_due' THEN
                           'status::text = ''STOCK_CONFIRMED''::text AND fulfillment_status::text = ''PENDING''::text '
                           || 'AND paid_at IS NULL AND pay_channel IS NULL AND pay_trade_no IS NULL '
                           || 'AND close_failure_count < 3 AND payment_expires_at_ms IS NOT NULL'
                   END
               AND ARRAY(SELECT pg_get_indexdef(i.indexrelid, k, true)
                           FROM generate_series(1, i.indnkeyatts) k ORDER BY k)
                   = string_to_array(spec.cols, ' ')
         )
    ) THEN
        RAISE EXCEPTION 'V8-V10 index contract mismatch' USING ERRCODE = 'P2104';
    END IF;
END
$v21$;
