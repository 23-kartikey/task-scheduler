DO $$ BEGIN
 IF to_regclass('public.tasks') IS NOT NULL THEN
  INSERT INTO jobs(id,type,payload,status,created_at,scheduled_at,next_attempt_at,attempt_count,max_attempts,legacy_task_id,last_error,completed_at)
  SELECT gen_random_uuid(),'REMINDER',coalesce(title,'') || ': ' || coalesce(description,''),
    CASE WHEN status='COMPLETED' THEN 'COMPLETED' WHEN status='FAILED' THEN 'DEAD_LETTER' ELSE 'PENDING' END,
    created_at AT TIME ZONE 'UTC', reminder_time AT TIME ZONE 'UTC', reminder_time AT TIME ZONE 'UTC',
    greatest(coalesce(retry_count,0),0),greatest(coalesce(retry_count,0)+1,3),id,
    CASE WHEN status='FAILED' THEN 'Migrated legacy failure' ELSE NULL END,
    CASE WHEN status='COMPLETED' THEN clock_timestamp() ELSE NULL END
  FROM tasks ON CONFLICT DO NOTHING;
 END IF;
END $$;
DO $$ BEGIN
 IF EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='public' AND table_name='creator' AND column_name='user_type') THEN
  EXECUTE 'INSERT INTO users(id,username) SELECT id,username FROM creator WHERE user_type=''USER'' ON CONFLICT (id) DO NOTHING';
  EXECUTE 'INSERT INTO bots(bot_id,name) SELECT id,name FROM creator WHERE user_type=''BOT'' ON CONFLICT (bot_id) DO NOTHING';
 END IF;
END $$;
