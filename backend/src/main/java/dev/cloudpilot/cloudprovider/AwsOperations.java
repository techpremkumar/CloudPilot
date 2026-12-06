package dev.cloudpilot.cloudprovider;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.ProfileCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesRequest;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.RebootInstancesRequest;

/** Uses a SEPARATE credentials profile (operator) from the read-only provider. Reboot only, tagged instances only. */
@Component
@ConditionalOnProperty(name = "cloudpilot.provider", havingValue = "aws")
public class AwsOperations implements OperationsProvider {

    private final Ec2Client ec2;

    AwsOperations(@Value("${cloudpilot.aws.region:ap-south-1}") String region,
                  @Value("${cloudpilot.aws.operator-profile:cloudpilot-operator}") String profile) {
        this.ec2 = Ec2Client.builder().region(Region.of(region))
                .credentialsProvider(ProfileCredentialsProvider.create(profile)).build();
    }

    @Override
    public String validate(String actionType, String targetId) {
        if (!"REBOOT_INSTANCE".equals(actionType)) {
            return "Unsupported action: " + actionType;
        }
        var res = ec2.describeInstances(DescribeInstancesRequest.builder().instanceIds(targetId).build());
        Instance i = res.reservations().stream().flatMap(r -> r.instances().stream()).findFirst().orElse(null);
        if (i == null) {
            return "Instance not found";
        }
        boolean managed = i.tags().stream()
                .anyMatch(t -> "cloudpilot:managed".equals(t.key()) && "true".equals(t.value()));
        if (!managed) {
            return "Instance is not tagged cloudpilot:managed=true";
        }
        boolean prod = i.tags().stream().anyMatch(t -> "env".equals(t.key()) && "prod".equalsIgnoreCase(t.value()));
        if (prod) {
            return "Production instances are excluded in the MVP";
        }
        if (!"running".equals(i.state().nameAsString())) {
            return "Instance is not running";
        }
        return null;
    }

    @Override
    public ExecutionResult execute(String actionType, String targetId) {
        String problem = validate(actionType, targetId);
        if (problem != null) {
            return new ExecutionResult(false, problem);
        }
        ec2.rebootInstances(RebootInstancesRequest.builder().instanceIds(targetId).build());
        return new ExecutionResult(true, "Reboot requested");
    }
}
