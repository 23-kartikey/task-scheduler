package com.karti.task_scheduler.service;

import java.util.List;

import org.springframework.stereotype.Service;

import com.karti.task_scheduler.entity.Status;
import com.karti.task_scheduler.entity.Task;
import com.karti.task_scheduler.exception.TaskNotFoundException;
import com.karti.task_scheduler.repository.TaskRepository;
import com.karti.task_scheduler.jobs.JobStore;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskService {
    
    private final TaskRepository repo;
    private final JobStore jobs;

    public TaskService(TaskRepository repo,JobStore jobs){
        this.repo=repo;
        this.jobs=jobs;
    }

    @Transactional
    public void saveTask(Task task){
        task.setId(null);
        task.setStatus(Status.PENDING);
        task.setRetryCount(0);
        repo.saveAndFlush(task);
        jobs.insertLegacy(UUID.randomUUID(),task.getId(),task.getTitle()+": "+(task.getDescription()==null?"":task.getDescription()),task.getReminderTime().toInstant(ZoneOffset.UTC));
    }

    public List<Task> getTasks(){
        return repo.findAll();
    }

    public Task getTasks(Long id){
        return repo.findById(id).orElse(null);
    }

    @Transactional
    public Task completeTask(Long id){
        Task task=repo.findByIdAndStatusIs(id, Status.PENDING).orElseThrow(()->new TaskNotFoundException(id));
        task.setStatus(Status.COMPLETED);
        repo.save(task);
        jobs.cancelLegacy(id);
        return task;
    }

}
