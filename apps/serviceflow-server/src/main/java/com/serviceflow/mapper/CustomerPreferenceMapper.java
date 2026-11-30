package com.serviceflow.mapper;

import com.serviceflow.model.PreferenceModels;
import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface CustomerPreferenceMapper {
    @Select(
            """
            SELECT kind,value,source_event_id,updated_at FROM customer_preference
            WHERE customer_id=#{customerId} ORDER BY kind
            """)
    List<PreferenceModels.Stored> preferences(@Param("customerId") long customerId);

    @Insert(
            """
            INSERT INTO customer_preference(customer_id,kind,value,source_event_id)
            VALUES(#{customerId},#{kind},#{value},#{sourceEventId})
            ON DUPLICATE KEY UPDATE value=#{value},source_event_id=#{sourceEventId},updated_at=CURRENT_TIMESTAMP(6)
            """)
    void save(
            @Param("customerId") long customerId,
            @Param("kind") PreferenceModels.Kind kind,
            @Param("value") String value,
            @Param("sourceEventId") String sourceEventId);

    @Delete("DELETE FROM customer_preference WHERE customer_id=#{customerId} AND kind=#{kind}")
    void delete(@Param("customerId") long customerId, @Param("kind") PreferenceModels.Kind kind);

    @Select(
            """
            SELECT s.customer_id,r.user_message_id FROM chat_session s
            JOIN chat_request r ON r.session_id=s.id
            WHERE s.id=#{sessionId} AND s.deleted_at IS NULL AND r.client_request_id=#{requestId}
            """)
    ChatSource chatSource(@Param("sessionId") long sessionId, @Param("requestId") String requestId);

    @Insert(
            """
            INSERT INTO customer_product_view(customer_id,product_id,viewed_on)
            SELECT #{customerId},p.id,#{date} FROM product p WHERE p.id=#{productId}
            ON DUPLICATE KEY UPDATE viewed_on=#{date}
            """)
    void recordView(
            @Param("customerId") long customerId, @Param("productId") long productId, @Param("date") LocalDate date);

    @Select(
            """
            SELECT p.brand,p.category,COUNT(*) AS views
            FROM customer_product_view v JOIN product p ON p.id=v.product_id
            WHERE v.customer_id=#{customerId} AND v.viewed_on >= #{since}
            GROUP BY p.brand,p.category ORDER BY views DESC,MAX(v.viewed_on) DESC,p.brand,p.category LIMIT 5
            """)
    List<PreferenceModels.Interest> recentInterests(
            @Param("customerId") long customerId, @Param("since") LocalDate since);

    @Delete("DELETE FROM customer_product_view WHERE customer_id=#{customerId}")
    void deleteViews(@Param("customerId") long customerId);

    @Select("SELECT DISTINCT brand FROM product ORDER BY brand")
    List<String> brands();

    @Select("SELECT DISTINCT category FROM product ORDER BY category")
    List<String> categories();

    record ChatSource(long customerId, String userMessageId) {}
}
