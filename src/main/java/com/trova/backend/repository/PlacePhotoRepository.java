package com.trova.backend.repository;

import com.trova.backend.entity.PlacePhoto;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface PlacePhotoRepository extends JpaRepository<PlacePhoto, Long> {

    List<PlacePhoto> findByPlaceIdOrderByPositionAsc(Long placeId);

    @Modifying
    @Query("delete from PlacePhoto p where p.placeId = :placeId")
    int deleteByPlaceId(@Param("placeId") Long placeId);
}
