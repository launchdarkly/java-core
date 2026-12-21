package com.launchdarkly.sdk.server.integrations;

import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

@SuppressWarnings("javadoc")
public class DynamoDbBatchWriteTest {
  private static List<WriteRequest> requests(int n) {
    List<WriteRequest> ret = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      Map<String, AttributeValue> item = Collections.singletonMap("k", AttributeValue.builder().s("v" + i).build());
      ret.add(WriteRequest.builder().putRequest(b -> b.item(item)).build());
    }
    return ret;
  }

  private static DynamoDbClient clientReturning(boolean leaveUnprocessed) {
    return (DynamoDbClient) Proxy.newProxyInstance(getClass0(), new Class<?>[] { DynamoDbClient.class },
        (proxy, method, args) -> {
          if (method.getName().equals("batchWriteItem")) {
            BatchWriteItemResponse.Builder rb = BatchWriteItemResponse.builder();
            if (leaveUnprocessed) {
              rb.unprocessedItems(Collections.singletonMap("table", requests(1)));
            }
            return rb.build();
          }
          throw new UnsupportedOperationException(method.getName());
        });
  }

  private static ClassLoader getClass0() {
    return DynamoDbBatchWriteTest.class.getClassLoader();
  }

  @Test
  public void batchWriteSucceedsWhenNothingUnprocessed() {
    DynamoDbDataStoreImpl.batchWriteRequests(clientReturning(false), "table", requests(30));
  }

  @Test
  public void batchWriteFailsWhenItemsAreUnprocessed() {
    try {
      DynamoDbDataStoreImpl.batchWriteRequests(clientReturning(true), "table", requests(30));
      fail("expected an exception for unprocessed items");
    } catch (IllegalStateException e) {
      assertEquals(true, e.getMessage().contains("unprocessed"));
    }
  }
}
