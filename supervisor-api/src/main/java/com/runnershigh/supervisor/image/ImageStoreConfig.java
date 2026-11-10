package com.runnershigh.supervisor.image;

import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ImageStoreConfig {

    @Bean
    ImageStore imageStore(@Value("${supervisor.images.store:none}") String store,
                          @Value("${supervisor.images.local-dir:./local-images}") String localDir) {
        if ("local-dir".equals(store)) {
            return new LocalDirectoryImageStore(Path.of(localDir));
        }
        return new UnavailableImageStore();
    }
}
