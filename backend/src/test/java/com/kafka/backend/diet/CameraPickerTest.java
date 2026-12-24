package com.kafka.backend.diet;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

class CameraPickerTest {
    @Test void pagesKeepWholeDatesAndExcludeOtherOwnersAndUnavailableItems() {
        UUID owner = UUID.randomUUID();
        var db = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:" + owner + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1"));
        db.execute("create table diet_camera_media(owner_id uuid,client_media_id uuid,captured_at timestamp,"
            + "offset_minutes int,captured_date date,image_ref uuid,deleted_at timestamp,purged_at timestamp,"
            + "purge_requested boolean)");
        var service = new DietCameraMediaService(db, () -> owner);
        var today = LocalDate.of(2026,12,24);
        for (int i=0; i<37; i++) {
            var date = i < 20 ? today : i < 32 ? today.minusDays(1) : today.minusDays(2);
            db.update("insert into diet_camera_media values(?,?,?,540,?,?,?,?,?)",
                i == 33 ? UUID.randomUUID() : owner, UUID.randomUUID(), date.atStartOfDay(), date,
                i == 34 ? null : UUID.randomUUID(), i == 35 ? date.atStartOfDay() : null, null, i == 36);
        }
        var first = service.picker(null,null);
        assertEquals(32,first.items().size());
        assertEquals(today.minusDays(1),first.older());
        var second = service.picker(null,first.older());
        assertEquals(1,second.items().size());
        assertNull(second.older());
        assertEquals(13,service.picker(today.minusDays(1),null).items().size());
        assertEquals(0,service.picker(today.minusDays(3),null).items().size());
    }

    @Test void previewHitDoesNotReadOriginalAndCacheIsOwnerScoped() throws Exception {
        var cache = new CameraPreviewCache();
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(800,400,BufferedImage.TYPE_INT_RGB),"jpeg",out);
        var owner = UUID.randomUUID();
        var image = UUID.randomUUID();
        var preview = cache.read(owner,image,400,out::toByteArray);
        assertSame(preview,cache.read(owner,image,400,() -> fail("repeated original read")));
        assertNotSame(preview,cache.read(UUID.randomUUID(),image,400,out::toByteArray));
        assertNotSame(preview,cache.read(owner,image,100,out::toByteArray));
    }
}
