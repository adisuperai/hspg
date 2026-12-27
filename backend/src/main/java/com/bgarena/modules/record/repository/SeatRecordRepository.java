package com.bgarena.modules.record.repository;

import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.bgarena.modules.record.model.SeatRecord;

public interface SeatRecordRepository extends JpaRepository<SeatRecord, Long> {
    /** One seat per bot only: four seats of one bot at one table say something else, and rooms have their own rules. */
    @Query("select s from SeatRecord s join s.game g join fetch s.bot where g.botSeats >= :minBots and g.mode not in ('ranked', 'room')")
    List<SeatRecord> findBotSeats(@Param("minBots") int minBots);

    @Query("select s from SeatRecord s join fetch s.game g join fetch s.bot where g.mode = 'ranked' order by g.id")
    List<SeatRecord> findDuelSeats();

    /** Every bot that has played, whatever the mode, with how many games. */
    @Query("select s.bot.name, count(distinct s.game.id) from SeatRecord s group by s.bot.name order by count(distinct s.game.id) desc")
    List<Object[]> countGamesByBot();

    /** One bot's seats with their games, newest game first. */
    @Query("select s from SeatRecord s join fetch s.game g where s.bot.name = :bot order by g.id desc")
    List<SeatRecord> findByBotNewestFirst(@Param("bot") String bot, Pageable page);
}
