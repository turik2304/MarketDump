\pset format unaligned
\pset tuples_only on
SELECT json_agg(r) FROM (
  SELECT cycle_id, primary_symbol AS symbol, provider, confidence_score AS prov_conf, timestamp::text AS ts,
    (SELECT s->>'direction'  FROM jsonb_array_elements(payload->'signals') s WHERE s->>'symbol' = primary_symbol LIMIT 1) AS direction,
    (SELECT (s->>'confidence')::float FROM jsonb_array_elements(payload->'signals') s WHERE s->>'symbol' = primary_symbol LIMIT 1) AS sig_conf
  FROM analysis_results
) r;
