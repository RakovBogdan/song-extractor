package io.github.bohdanrakov.resourceprocessor.consumers;

import io.github.bohdanrakov.resourceprocessor.services.MP3ParserService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.function.Consumer;

@Component("resourceCreatedConsumer")
public class ResourceCreatedConsumer implements Consumer<Long> {

    private static final Logger logger = LoggerFactory.getLogger(ResourceCreatedConsumer.class);

    private final MP3ParserService mp3ParserService;

    public ResourceCreatedConsumer(MP3ParserService mp3ParserService) {
        this.mp3ParserService = mp3ParserService;
    }

    @Override
    public void accept(Long resourceId) {
        logger.info("Processing resource with id={}", resourceId);
        mp3ParserService.processNewResource(resourceId);
    }
}
