require "test_helper"

class ErrorsTest < Minitest::Test
  def test_target_blocked_is_a_permission_denied
    cls = DoubleCrawl::APIError.class_for(403, "target_blocked")
    assert_equal DoubleCrawl::TargetBlockedError, cls
    assert_operator cls, :<, DoubleCrawl::PermissionDeniedError
  end

  def test_other_403_stays_plain
    assert_equal DoubleCrawl::PermissionDeniedError, DoubleCrawl::APIError.class_for(403, "requester_suspended")
  end
end
