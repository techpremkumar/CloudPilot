package dev.cloudpilot.cloudprovider;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricStatisticsRequest;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;

/** Read-only AWS access. Use credentials from a READ-ONLY profile (see docs/RUN.md). */
@Component
@ConditionalOnProperty(name = "cloudpilot.provider", havingValue = "aws")
public class AwsCloudProvider implements CloudProvider {

    private final CloudWatchClient cloudWatch;
    private final Ec2Client ec2;

    AwsCloudProvider(@Value("${cloudpilot.aws.region:ap-south-1}") String region) {
        Region r = Region.of(region);
        this.cloudWatch = CloudWatchClient.builder().region(r).build();
        this.ec2 = Ec2Client.builder().region(r).build();
    }

    @Override
    public String name() {
        return "aws";
    }

    @Override
    public List<ResourceInfo> listResources() {
        return ec2.describeInstances().reservations().stream()
                .flatMap(r -> r.instances().stream())
                .map(i -> new ResourceInfo(i.instanceId(), nameTag(i), "EC2", i.state().nameAsString()))
                .toList();
    }

    @Override
    public List<MetricPoint> metrics(String externalId, String metric, Instant from, Instant to) {
        if (!"CPU_UTILIZATION".equals(metric)) {
            return List.of(); // memory/disk need the CloudWatch Agent; not enabled in the MVP
        }
        var req = GetMetricStatisticsRequest.builder()
                .namespace("AWS/EC2")
                .metricName("CPUUtilization")
                .dimensions(Dimension.builder().name("InstanceId").value(externalId).build())
                .startTime(from)
                .endTime(to)
                .period(300)
                .statistics(Statistic.AVERAGE)
                .build();
        return cloudWatch.getMetricStatistics(req).datapoints().stream()
                .map(d -> new MetricPoint(d.timestamp(), d.average()))
                .sorted(Comparator.comparing(MetricPoint::ts))
                .toList();
    }

    private static String nameTag(Instance i) {
        return i.tags().stream().filter(t -> "Name".equals(t.key())).map(t -> t.value()).findFirst()
                .orElse(i.instanceId());
    }
}
