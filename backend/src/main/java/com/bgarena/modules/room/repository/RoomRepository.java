package com.bgarena.modules.room.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import com.bgarena.modules.room.model.Room;

public interface RoomRepository extends JpaRepository<Room, Long> {
    Optional<Room> findByName(String name);

    List<Room> findAllByOrderByLastUsedAtDesc();

    @Transactional
    void deleteByLastUsedAtBefore(Instant time);
}
