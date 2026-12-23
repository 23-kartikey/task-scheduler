package com.karti.task_scheduler.jobs;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JobStore {
    private final JdbcTemplate db;
    public JobStore(JdbcTemplate db) { this.db = db; }

    public record Job(UUID id, String type, String payload, String status, Instant createdAt,
        Instant scheduledAt, Instant nextAttemptAt, int attemptCount, int maxAttempts,
        String lastError, String workerId, @com.fasterxml.jackson.annotation.JsonIgnore UUID claimToken, Instant leaseExpiresAt,
        Instant startedAt, Instant completedAt, String idempotencyKey) {}

    private Job map(ResultSet r, int row) throws SQLException {
        return new Job(r.getObject("id", UUID.class),r.getString("type"),r.getString("payload"),r.getString("status"),
            r.getTimestamp("created_at").toInstant(),r.getTimestamp("scheduled_at").toInstant(),
            r.getTimestamp("next_attempt_at").toInstant(),r.getInt("attempt_count"),r.getInt("max_attempts"),
            r.getString("last_error"),r.getString("worker_id"),r.getObject("claim_token",UUID.class),
            instant(r,"lease_expires_at"),instant(r,"started_at"),instant(r,"completed_at"),r.getString("idempotency_key"));
    }
    private Instant instant(ResultSet r,String name) throws SQLException {
        var t=r.getTimestamp(name); return t==null?null:t.toInstant();
    }
    public Job get(UUID id) { return db.query("SELECT * FROM jobs WHERE id=?",this::map,id).stream().findFirst().orElse(null); }
    public Job byKey(String key) { return db.query("SELECT * FROM jobs WHERE idempotency_key=?",this::map,key).stream().findFirst().orElse(null); }
    public Job insert(UUID id,String type,String payload,Instant when,int max,String key,String hash) {
            db.update("INSERT INTO jobs(id,type,payload,scheduled_at,next_attempt_at,max_attempts,idempotency_key,request_hash) VALUES (?,?,?,?,?,?,?,?)",
                id,type,payload,java.sql.Timestamp.from(when),java.sql.Timestamp.from(when),max,key,hash);
            return get(id);
    }
    public void insertLegacy(UUID id,Long taskId,String payload,Instant when) {
        db.update("INSERT INTO jobs(id,type,payload,scheduled_at,next_attempt_at,max_attempts,legacy_task_id) VALUES (?,'REMINDER',?,?,?,3,?)",id,payload,java.sql.Timestamp.from(when),java.sql.Timestamp.from(when),taskId);
    }
    @Transactional
    public List<Job> claim(int limit,String worker,long leaseSeconds) {
        List<UUID> ids=db.query("SELECT id FROM jobs WHERE status IN ('PENDING','RETRY_WAIT') AND next_attempt_at<=clock_timestamp() ORDER BY next_attempt_at,id LIMIT ? FOR UPDATE SKIP LOCKED",
            (r,n)->r.getObject(1,UUID.class),limit);
        for(UUID id:ids) {
            UUID token=UUID.randomUUID();
            db.update("UPDATE jobs SET status='RUNNING',attempt_count=attempt_count+1,worker_id=?,claim_token=?,started_at=NULL,lease_expires_at=clock_timestamp()+(? * interval '1 second') WHERE id=?",
                worker,token,leaseSeconds,id);
            db.update("INSERT INTO job_attempts(job_id,attempt_number,claim_token,worker_id,started_at) SELECT id,attempt_count,claim_token,worker_id,clock_timestamp() FROM jobs WHERE id=?",id);
        }
        return ids.stream().map(this::get).toList();
    }
    @Transactional
    public boolean start(Job job) {
        int n=db.update("UPDATE jobs SET started_at=clock_timestamp() WHERE id=? AND status='RUNNING' AND claim_token=? AND lease_expires_at>clock_timestamp()",job.id(),job.claimToken());
        if(n==1) db.update("UPDATE job_attempts SET started_at=(SELECT started_at FROM jobs WHERE id=?) WHERE claim_token=?",job.id(),job.claimToken());
        return n==1;
    }
    @Transactional
    public boolean complete(Job job) {
        int count=db.update("UPDATE jobs SET status='COMPLETED',completed_at=clock_timestamp(),claim_token=NULL,worker_id=NULL,lease_expires_at=NULL WHERE id=? AND status='RUNNING' AND claim_token=? AND lease_expires_at>clock_timestamp()",job.id(),job.claimToken());
        if(count==1) {
            db.update("UPDATE job_attempts SET outcome='COMPLETED',finished_at=clock_timestamp() WHERE claim_token=?",job.claimToken());
            db.update("UPDATE tasks SET status='COMPLETED' WHERE id=(SELECT legacy_task_id FROM jobs WHERE id=?) AND status='PENDING'",job.id());
        }
        return count==1;
    }
    @Transactional
    public boolean fail(Job job,String error,boolean retryable,long delayMs) {
        boolean retry=retryable && job.attemptCount()<job.maxAttempts();
        int count=db.update("UPDATE jobs SET status=?,last_error=?,next_attempt_at=clock_timestamp()+(? * interval '1 millisecond'),completed_at=CASE WHEN ? THEN NULL ELSE clock_timestamp() END,claim_token=NULL,worker_id=NULL,lease_expires_at=NULL WHERE id=? AND status='RUNNING' AND claim_token=? AND lease_expires_at>clock_timestamp()",
            retry?"RETRY_WAIT":"DEAD_LETTER",error,delayMs,retry,job.id(),job.claimToken());
        if(count==1) db.update("UPDATE job_attempts SET outcome=?,error=?,finished_at=clock_timestamp() WHERE claim_token=?",retry?"RETRY_WAIT":"DEAD_LETTER",error,job.claimToken());
        return count==1;
    }
    @Transactional
    public boolean release(Job job) {
        int n=db.update("UPDATE jobs SET status='RETRY_WAIT',next_attempt_at=clock_timestamp(),attempt_count=attempt_count-1,claim_token=NULL,worker_id=NULL,lease_expires_at=NULL WHERE id=? AND status='RUNNING' AND claim_token=?",job.id(),job.claimToken());
        if(n==1) db.update("UPDATE job_attempts SET outcome='REJECTED',finished_at=clock_timestamp() WHERE claim_token=?",job.claimToken());
        return n==1;
    }
    @Transactional
    public int recover(int limit) {
        List<Job> jobs=db.query("SELECT * FROM jobs WHERE status='RUNNING' AND lease_expires_at<clock_timestamp() ORDER BY lease_expires_at,id LIMIT ? FOR UPDATE SKIP LOCKED",this::map,limit);
        for(Job job:jobs) {
            boolean retry=job.attemptCount()<job.maxAttempts();
            db.update("UPDATE jobs SET status=?,next_attempt_at=clock_timestamp(),last_error='Lease expired',completed_at=CASE WHEN ? THEN NULL ELSE clock_timestamp() END,claim_token=NULL,worker_id=NULL,lease_expires_at=NULL WHERE id=? AND claim_token=?",
                retry?"RETRY_WAIT":"DEAD_LETTER",retry,job.id(),job.claimToken());
            db.update("UPDATE job_attempts SET outcome='LEASE_EXPIRED',error='Lease expired',finished_at=clock_timestamp() WHERE claim_token=?",job.claimToken());
        }
        return jobs.size();
    }
    public boolean cancel(UUID id) { return db.update("UPDATE jobs SET status='CANCELLED',completed_at=clock_timestamp() WHERE id=? AND status IN ('PENDING','RETRY_WAIT')",id)==1; }
    public void cancelLegacy(Long taskId) { db.update("UPDATE jobs SET status='CANCELLED',completed_at=clock_timestamp() WHERE legacy_task_id=? AND status IN ('PENDING','RETRY_WAIT')",taskId); }
    public boolean retry(UUID id) { return db.update("UPDATE jobs SET status='PENDING',attempt_count=0,next_attempt_at=clock_timestamp(),last_error=NULL,completed_at=NULL WHERE id=? AND status='DEAD_LETTER'",id)==1; }
    public List<Job> list(String status,String type,int size,int offset) {
        StringBuilder sql=new StringBuilder("SELECT * FROM jobs WHERE 1=1");
        java.util.List<Object> args=new java.util.ArrayList<>();
        if(status!=null){sql.append(" AND status=?");args.add(status);}
        if(type!=null){sql.append(" AND type=?");args.add(type);}
        sql.append(" ORDER BY created_at DESC,id LIMIT ? OFFSET ?");args.add(size);args.add(offset);
        return db.query(sql.toString(),this::map,args.toArray());
    }
    public List<java.util.Map<String,Object>> attempts(UUID id) { return db.queryForList("SELECT attempt_number,worker_id,started_at,finished_at,outcome,error FROM job_attempts WHERE job_id=? ORDER BY attempt_number,id",id); }
    public void deliver(UUID id,String message) { db.update("INSERT INTO notification_deliveries(job_id,message) VALUES (?,?) ON CONFLICT (job_id) DO NOTHING",id,message); }
}
