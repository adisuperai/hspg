package com.bgarena.modules.room.model;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** A named place to wait in. Whoever holds the owner token decides the settings and who plays. */
@Entity
@Table(name = "rooms")
public class Room {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 20)
    private String name;

    @Column(nullable = false, columnDefinition = "text")
    private String settings;

    @Column(nullable = false, length = 64)
    private String ownerHash;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    @Column(nullable = false)
    private Instant lastUsedAt = Instant.now();

    protected Room() {
    }

    public Room(String name, String settings, String ownerHash) {
        this.name = name;
        this.settings = settings;
        this.ownerHash = ownerHash;
    }

    public String getName() { return name; }
    public String getSettings() { return settings; }
    public String getOwnerHash() { return ownerHash; }

    public void setSettings(String settings) { this.settings = settings; }
    public void touch() { this.lastUsedAt = Instant.now(); }
}
