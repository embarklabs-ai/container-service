package org.nrg.containers.events;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.MockitoJUnitRunner;
import org.nrg.containers.api.ContainerControlApi;
import org.nrg.containers.api.KubernetesClientFactory;
import org.nrg.containers.events.model.ContainerEvent;
import org.nrg.containers.events.model.DockerContainerEvent;
import org.nrg.containers.exceptions.DockerServerException;
import org.nrg.containers.jms.utils.QueueUtils;
import org.nrg.containers.model.server.docker.Backend;
import org.nrg.containers.model.server.docker.DockerServerBase.DockerServer;
import org.nrg.containers.services.ContainerService;
import org.nrg.containers.services.DockerServerService;
import org.nrg.framework.services.NrgEventServiceI;
import org.nrg.xdat.servlet.XDATServlet;
import org.nrg.xft.schema.XFTManager;
import org.nrg.xnat.services.XnatAppInfo;
import org.springframework.jms.core.JmsTemplate;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The Docker tick's check for containers whose "die" event was lost (upstream #30). On 3.9.x only the primary
 * node runs the status updater, so there is no leader lock; otherwise these are upstream's tests.
 */
@RunWith(MockitoJUnitRunner.class)
public class ContainerStatusUpdaterMissedExitTest {
    @Mock private ContainerControlApi containerControlApi;
    @Mock private ContainerService containerService;
    @Mock private DockerServerService dockerServerService;
    @Mock private NrgEventServiceI eventService;
    @Mock private XnatAppInfo xnatAppInfo;
    @Mock private KubernetesClientFactory kubernetesClientFactory;
    @Mock private JmsTemplate jmsTemplate;

    private MockedStatic<XFTManager> mockedXftManager;
    private MockedStatic<XDATServlet> mockedXdatServlet;

    private ContainerStatusUpdater updater;

    @Before
    public void setUp() throws Exception {
        mockedXftManager = mockStatic(XFTManager.class);
        mockedXftManager.when(XFTManager::isInitialized).thenReturn(true);
        mockedXdatServlet = mockStatic(XDATServlet.class);
        mockedXdatServlet.when(XDATServlet::isDatabasePopulateOrUpdateCompleted).thenReturn(true);
        when(xnatAppInfo.isPrimaryNode()).thenReturn(true);
        when(containerControlApi.canConnect()).thenReturn(true);
        when(containerControlApi.getContainerEvents(any(), any())).thenReturn(Collections.emptyList());

        updater = new ContainerStatusUpdater(containerControlApi, containerService, dockerServerService,
                eventService, xnatAppInfo, kubernetesClientFactory, jmsTemplate);
    }

    @After
    public void tearDown() {
        mockedXdatServlet.closeOnDemand();
        mockedXftManager.closeOnDemand();
    }

    private static DockerServer dockerServer(final Date lastEventCheckTime) {
        return DockerServer.builder()
                .name("Test server")
                .host("unix:///var/run/docker.sock")
                .backend(Backend.DOCKER)
                .lastEventCheckTime(lastEventCheckTime)
                .build();
    }

    @Test
    public void dockerTickThrowsTheDieEventForAContainerThatExitedWithoutOne() throws Exception {
        final Date lastEventCheckTime = new Date(1795137026000L);
        final List<String> noExitRecorded = Arrays.asList("container-1", "container-2");
        final DockerContainerEvent missedExit = DockerContainerEvent.create(DockerContainerEvent.EXIT_STATUS,
                "container-1", new Date(1795137025778L), 1795137025778357966L, Collections.singletonMap("exitCode", "0"));
        when(dockerServerService.getServer()).thenReturn(dockerServer(lastEventCheckTime));
        when(containerService.retrieveDockerContainerIdsWithNoExit()).thenReturn(noExitRecorded);
        when(containerControlApi.getExitEventsForContainers(eq(noExitRecorded), any()))
                .thenReturn(Collections.singletonList(missedExit));

        try (final MockedStatic<QueueUtils> queueUtils = mockStatic(QueueUtils.class)) {
            updater.run();

            queueUtils.verify(() -> QueueUtils.sendJmsRequest(any(JmsTemplate.class), eq(ContainerEvent.QUEUE), eq(missedExit)));
        }

        // Only containers that finished before a checkpoint written at least the grace ago: a "die" from after
        // it may still be on its way through the queue.
        verify(containerControlApi).getExitEventsForContainers(noExitRecorded,
                new Date(lastEventCheckTime.getTime() - ContainerStatusUpdater.DIE_EVENT_LAG.toMillis()));
        verify(dockerServerService).update(any());
    }

    @Test
    public void dockerExitCheckCountsTheGraceFromWhenTheDieWasQueued() throws Exception {
        // Polling paused: the first tick after it starts from a checkpoint long ago, and queues the real "die"
        // of every container that finished during the pause. The next tick starts 10 seconds later.
        final long nowMillis = System.currentTimeMillis();
        final Date beforePause = new Date(nowMillis - TimeUnit.MINUTES.toMillis(5) + 250);
        final Date afterPause = new Date(nowMillis - TimeUnit.SECONDS.toMillis(10));
        final List<String> noExitRecorded = Collections.singletonList("container-1");
        when(dockerServerService.getServer()).thenReturn(dockerServer(beforePause), dockerServer(afterPause));
        when(containerService.retrieveDockerContainerIdsWithNoExit()).thenReturn(noExitRecorded);

        updater.run();
        updater.run();

        // Both ticks only report containers that finished before the pause, rounded down to the second the
        // events were asked for up to, less the lag of a "die" behind the finish time. A container that finished
        // during the pause had its "die" queued 10 seconds ago.
        verify(containerControlApi, times(2)).getExitEventsForContainers(noExitRecorded,
                new Date(beforePause.getTime() / 1000 * 1000 - ContainerStatusUpdater.DIE_EVENT_LAG.toMillis()));
    }

    @Test
    public void dockerExitCheckWaitsUntilACheckpointIsOldEnough() throws Exception {
        // The checkpoint was written 5 seconds ago: the "die" events before it may still be queued.
        when(dockerServerService.getServer())
                .thenReturn(dockerServer(new Date(System.currentTimeMillis() - TimeUnit.SECONDS.toMillis(5))));

        updater.run();

        verify(containerService, never()).retrieveDockerContainerIdsWithNoExit();
        verify(containerControlApi, never()).getExitEventsForContainers(any(), any());
        verify(dockerServerService).update(any());
    }

    @Test
    public void dockerTickDoesNotAskDockerAboutExitsWhenEveryContainerHasOne() throws Exception {
        when(dockerServerService.getServer()).thenReturn(dockerServer(new Date(0L)));
        when(containerService.retrieveDockerContainerIdsWithNoExit()).thenReturn(Collections.emptyList());

        updater.run();

        verify(containerControlApi, never()).getExitEventsForContainers(any(), any());
    }

    @Test
    public void dockerCheckpointStillMovesWhenTheExitCheckFails() throws Exception {
        when(dockerServerService.getServer()).thenReturn(dockerServer(new Date(0L)));
        when(containerService.retrieveDockerContainerIdsWithNoExit()).thenReturn(Collections.singletonList("container-1"));
        when(containerControlApi.getExitEventsForContainers(any(), any())).thenThrow(new DockerServerException("docker is down"));

        updater.run();

        verify(dockerServerService).update(any());
    }
}
