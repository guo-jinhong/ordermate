package com.ecommerce.repository;

import com.ecommerce.entity.Address;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;

@Repository
public interface AddressRepository extends JpaRepository<Address, Long> {
    List<Address> findByUserId(Long userId);
    Optional<Address> findByUserIdAndIsDefault(Long userId, Integer isDefault);

    /** 确认准备与批准在下单事务内锁定当前地址，避免与地址编辑交叉。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM Address a WHERE a.id = :id")
    Optional<Address> findByIdForUpdate(@Param("id") Long id);

    @Modifying
    @Query("UPDATE Address a SET a.isDefault = 0 WHERE a.user.id = :userId")
    int clearDefaultByUserId(@Param("userId") Long userId);
}