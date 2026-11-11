      case "nonetRecordingCapabilities": {
        result.success(1);
        break;
      }
      case "stopRecordToFile": {
        Integer recorderId = call.argument("recorderId");
        String albumName = call.argument("albumName");
        String purpose = call.argument("nonetToken");
        getUserMediaImpl.stopRecording(recorderId, albumName, purpose, (error, released) -> {
          if (error == null) {
            result.success(null);
          } else {
            Map<String, Object> details = new HashMap<>();
            details.put("released", released);
            result.error("nonet-recording-close", "Recording could not close cleanly", details);
          }
        });
        break;
      }
      case "nonetRecordingState": {
        Integer recorderId = call.argument("recorderId");
        result.success(getUserMediaImpl.nonetRecordingError(recorderId, call.argument("nonetToken")));
        break;
      }
