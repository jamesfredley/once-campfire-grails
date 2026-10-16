package campfire

import java.nio.file.Path

import grails.boot.GrailsApp
import grails.boot.config.GrailsAutoConfiguration

import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
class Application extends GrailsAutoConfiguration {
    static void main(String[] args) {
        GrailsApp.run(Application, args)
    }

    @Bean(destroyMethod = 'close')
    Database campfireDatabase(@Value('${campfire.db:data/campfire.sqlite}') String path,
                              @Value('${campfire.read-pool:16}') int readPool,
                              @Value('${campfire.bench-session:false}') boolean benchSession) {
        Database.open(Path.of(path), readPool, benchSession)
    }

    @Bean
    ResponseCache responseCache(@Value('${campfire.cache-mb:64}') int megabytes) {
        new ResponseCache(megabytes)
    }

    @Bean
    RoomEvents roomEvents() {
        new RoomEvents()
    }

    @Bean
    CampfireEngine campfireEngine(Database database, ResponseCache cache, RoomEvents events) {
        new CampfireEngine(database, cache, events)
    }

    @Bean
    @ConditionalOnProperty(name = 'campfire.filter.enabled', havingValue = 'true', matchIfMissing = true)
    FilterRegistrationBean campfireFilter(CampfireEngine engine) {
        FilterRegistrationBean registration = new FilterRegistrationBean()
        registration.filter = new CampfireFilter(engine)
        registration.order = Integer.MIN_VALUE
        registration.asyncSupported = true
        registration.addUrlPatterns('/*')
        registration.name = 'campfireFilter'
        registration
    }
}
